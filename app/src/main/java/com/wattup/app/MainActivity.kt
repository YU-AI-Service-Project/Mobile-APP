package com.wattup.app

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.app.Activity
import android.app.Dialog
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.Gravity
import android.view.ViewGroup.LayoutParams
import android.widget.ProgressBar
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.SearchView
import android.widget.LinearLayout
import android.widget.ToggleButton
import com.kakao.vectormap.*
import com.kakao.vectormap.camera.CameraUpdateFactory
import com.kakao.vectormap.label.Label
import com.kakao.vectormap.label.LabelOptions
import com.kakao.vectormap.label.LabelStyle
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private var guest = false
    private var candidate = SearchPoint.DAEGU
    private var candidateName: String? = "대구 기본 위치"
    private var confirmedName: String? = null
    private var confirmed: SearchPoint? = null
    private var mapView: MapView? = null
    private var liveMap: KakaoMap? = null
    private var marker: Label? = null
    private var preview: PreviewMap? = null
    private var filter = NearbyFilter()
    private var listMode = false
    private var mapFullscreen = false
    private var backRegistered = false
    private val internalBack by lazy { android.window.OnBackInvokedCallback { returnToPreviousView() } }
    private var locationMessage = ""
    private var recommendationMode = false
    private var rows = emptyList<StationRow>()
    private val stationLabels = mutableListOf<Label>()
    private var detailSheet: Dialog? = null
    private val speedWorker = Executors.newFixedThreadPool(2)
    private val arrivalWorker = Executors.newFixedThreadPool(5)
    private var arrivalWarning: Pair<StationRow, Arrival>? = null
    private var warningRevision = -1
    private var warningRequestedFor = -1
    private val speedLookups = mutableMapOf<String, String?>()
    @Volatile private var requestId = 0
    private val nearbyWork = LatestWork()
    private val recommendationWork = LatestWork()
    private val detailWork = LatestWork()
    private val placeWork = LatestWork()
    private val favoritesWork = LatestWork()
    private var requestedFilter: NearbyFilter? = null
    private var nearbyNotice = ""
    private var recommendationNotice = ""
    private val source: StationSource by lazy {
        val url = getString(R.string.wattup_api_base_url)
        if (url.isBlank()) NearbySource(applicationContext) else HttpStationSource(url, allowLocalHttp = resources.getBoolean(R.bool.allow_local_http))
    }
    private val guestLibrary by lazy { GuestLibrary(this) }
    private val manager by lazy { getSystemService(LOCATION_SERVICE) as LocationManager }
    private val handler = Handler(Looper.getMainLooper())
    private var listener: LocationListener? = null
    private var detailObservation: StationRow? = null
    private var predictionPending = false
    private var displayedDetail: StationDetail? = null
    private var nearbyResult: NearbyResult? = null
    private var recommendationResult: Recommendations? = null
    private var favoritesTick: ((Long) -> Unit)? = null
    private var lastSearchAt = 0L
    private val freshnessTick = object : Runnable {
        override fun run() {
            if (guest) {
                // 관측은 10분 뒤 만료되므로, 화면을 켜 둔 동안 5분마다 자동으로 새로 받아 '정보 확인 필요'로 바뀌지 않게 한다
                val point = confirmed
                if (point != null && lastSearchAt > 0 && System.currentTimeMillis() - lastSearchAt >= AUTO_REFRESH_MS) {
                    search(point)
                }
                updateFreshness()
            }
            handler.postDelayed(this, 1000)
        }
    }

    private fun updateFreshness() {
        val now = System.currentTimeMillis()
        if (rows.any { it.at(now) !== it }) {
            rows = rows.map { it.at(now) }.filterNot { filter.availableOnly && it.status == Availability.UNKNOWN }
            renderStations()
            updateNearbySummary()
        }
        detailSheet?.let { sheet ->
            val row = detailObservation?.at(now)
            if (row != null) {
                detailObservation = row
                renderObservation(sheet, row, displayedDetail, now)
            }
        }
        favoritesTick?.invoke(now)
        val recommendations = recommendationResult ?: return
        val updated = recommendations.at(now, filter.availableOnly)
        if (updated !== recommendations) {
            recommendationResult = updated
            renderRecommendations(updated)
        }
    }

    private fun updateNearbySummary() {
        val summary = listOfNotNull(nearbyResult?.summary(rows.size), nearbyNotice.takeIf { it.isNotEmpty() }).joinToString(" · ")
        val point = confirmed ?: return
        val origin = confirmedName ?: "지도 핀"
        val sample = if (source is HttpStationSource) "" else "${source.description} · "
        text(R.id.result).text = keepTogether("$origin 기준") + " · " + keepTogether("반경 ${filter.radiusText}") + " · " +
            keepTogether(filter.title) + "\n" + sample + summary
    }

    private fun renderObservation(sheet: Dialog, row: StationRow, detail: StationDetail?, now: Long) {
        fun show(id: Int, value: String) {
            val view = sheet.findViewById<TextView>(id)
            if (view.text.toString() != value) view.text = value
        }
        val stale = row.staleObservation
        show(R.id.detail_current, "현재 상태\n${keepTogether(row.badge)}")
        sheet.findViewById<TextView>(R.id.detail_current).setTextColor(row.status.color)
        val timestamp = when {
            row.asOf.isBlank() -> "관측 시각 미제공"
            row.expiresAt == null -> row.observedLabel.orEmpty()
            else -> {
                val age = ((now - (row.expiresAt - 600000L)) / 60000L).coerceAtLeast(0)
                if (age == 0L) "방금 관측" else "${age}분 전 관측"
            }
        }
        val freshness = if (stale || !row.countsReliable) "정보 확인 필요" else "정상 갱신"
        show(R.id.detail_fresh, "$freshness · $timestamp")
        sheet.findViewById<TextView>(R.id.detail_fresh).setTextColor(getColor(R.color.body))
        if (detail == null) return
        fun count(label: String, value: Int?) = keepTogether("$label ${value?.let { "${it}대" } ?: "정보 없음"}")
        val counts = listOf(count("전체", row.total), count("가용", row.available), count("충전 중", row.charging),
            count("고장·점검", row.other), count("미확인", row.unknown)).joinToString(" · ")
        show(R.id.detail_counts, if (stale || !row.countsReliable) "현재 대수 확인 필요" else counts)
        val units = detail.chargers.joinToString("\n") { it.label(now, stale) }.ifEmpty { "정보 없음" }
        show(R.id.detail_units, "충전기별 상태\n$units")
        val predictionExpired = detail.predictionExpiresAt?.let { now >= it } == true
        val forecast = when {
            stale || predictionExpired -> "도착 시\n예측 정보 부족"
            predictionPending -> "도착 시\n조회 중"
            else -> detail.compactForecastLabel
        }
        show(R.id.detail_forecast, forecast)
        val gauge = sheet.findViewById<ProgressBar>(R.id.detail_gauge)
        val percent = detail.percent
        gauge.visibility = if (!stale && !predictionExpired && percent != null) View.VISIBLE else View.GONE
        if (percent != null) gauge.progress = percent
    }

    private val timeout = Runnable { locationUnavailable() }

    private fun text(id: Int) = findViewById<TextView>(id)
    private fun format(point: SearchPoint) =
        String.format(Locale.US, "%.5f, %.5f", point.latitude, point.longitude)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState?.getBoolean("guest") == true) {
            candidate = SearchPoint(savedInstanceState.getDouble("lat"), savedInstanceState.getDouble("lon"))
            candidateName = savedInstanceState.getString("candidateName")
            confirmedName = savedInstanceState.getString("confirmedName")
            filter = NearbyFilter(Speed.valueOf(savedInstanceState.getString("speed") ?: "ALL"),
                savedInstanceState.getBoolean("availableOnly"), savedInstanceState.getBoolean("dcCombo"), savedInstanceState.getInt("radiusM", 3000))
            listMode = savedInstanceState.getBoolean("listMode")
            mapFullscreen = savedInstanceState.getBoolean("mapFullscreen")
            recommendationMode = savedInstanceState.getBoolean("recommendationMode")
            openSearch()
            if (savedInstanceState.containsKey("queryLat")) {
                search(SearchPoint(savedInstanceState.getDouble("queryLat"), savedInstanceState.getDouble("queryLon")))
            } else if (candidateName != null) locate() else updateViewMode()
        } else {
            setContentView(R.layout.activity_guest)
            findViewById<Button>(R.id.kakao_login).setOnClickListener { showLoginOptions() }
            findViewById<Button>(R.id.google_login).setOnClickListener { showLoginOptions() }
            findViewById<Button>(R.id.browse).setOnClickListener {
                openSearch()
                if (getString(R.string.wattup_api_base_url).isBlank()) search(candidate)
                locate()
            }
        }
    }

    private fun openSearch() {
        guest = true
        setContentView(R.layout.activity_search)
        window.decorView.systemUiVisibility = window.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        setupStationControls()
        findViewById<Button>(R.id.locate).setOnClickListener { locate() }
        findViewById<Button>(R.id.search).setOnClickListener {
            stopLocation()
            search(candidate)
        }
        startMap()
        renderPin(false)
    }

    private fun startMap() {
        val key = getString(R.string.kakao_native_app_key)
        if (key.isBlank()) {
            openPreview()
        } else {
            KakaoMapSdk.init(applicationContext, key)
            val container = findViewById<FrameLayout>(R.id.map_container)
            val view = layoutInflater.inflate(R.layout.activity_map, container, false) as MapView
            preview = null
            container.removeAllViews()
            container.addView(view)
            text(R.id.hint).setOnClickListener(null)
            mapView = view
            text(R.id.hint).text = "지도를 눌러 검색할 위치를 선택하세요."
            view.start(object : MapLifeCycleCallback() {
                override fun onMapDestroy() {}
                override fun onMapError(error: Exception) {
                    runOnUiThread { if (!isDestroyed && !isFinishing && mapView === view) openPreview() }
                }
            }, object : KakaoMapReadyCallback() {
                override fun getPosition() = LatLng.from(candidate.latitude, candidate.longitude)
                override fun getZoomLevel() = 15
                override fun onMapReady(kakaoMap: KakaoMap) {
                    if (mapView !== view || isDestroyed) return
                    liveMap = kakaoMap
                    renderPin(true)
                    renderStations()
                    kakaoMap.setOnLabelClickListener { _, _, label ->
                        val row = rows.find { it.id == label.labelId }
                        if (row != null) openDetail(row)
                        row != null
                    }
                    kakaoMap.setOnMapClickListener { _, position, _, _ ->
                        selectPin(SearchPoint(position.latitude, position.longitude))
                    }
                }
            })
        }
        renderPin(false)
    }

    private fun openPreview() {
        liveMap = null
        stationLabels.clear()
        marker = null
        mapView = null
        val container = findViewById<FrameLayout>(R.id.map_container)
        container.removeAllViews()
        val picker = PreviewMap(this, ::selectPin, ::openDetail)
        picker.center = candidate
        picker.pin = candidate
        picker.stations = rows
        picker.contentDescription = "개발용 좌표판"
        preview = picker
        container.addView(picker)
        val hint = text(R.id.hint)
        if (getString(R.string.kakao_native_app_key).isBlank()) {
            hint.text = "지도 미연결 · 개발용 좌표판을 눌러 핀을 선택하세요."
        } else {
            hint.text = "지도 연결 실패 · 여기를 눌러 다시 연결"
            hint.setOnClickListener { startMap() }
        }
    }

    private fun setupStationControls() {
        findViewById<Button>(R.id.map_fullscreen).setOnClickListener {
            mapFullscreen = !mapFullscreen
            updateViewMode()
        }
        findViewById<Button>(R.id.place_search).setOnClickListener { openPlaceSearch() }
        findViewById<Button>(R.id.my_page).setOnClickListener { openMyPage() }
        findViewById<ListView>(R.id.station_list).setOnItemClickListener { _, _, index, _ ->
            rows.getOrNull(index)?.let(::openDetail)
        }
        findViewById<ListView>(R.id.map_station_list).setOnItemClickListener { _, _, index, _ ->
            rows.getOrNull(index)?.let(::openDetail)
        }
        val more = findViewById<Button>(R.id.filter_more)
        val filters = findViewById<View>(R.id.filters)
        more.setOnClickListener {
            val opening = filters.visibility != View.VISIBLE
            filters.visibility = if (opening) View.VISIBLE else View.GONE
            more.text = if (opening) "필터 접기" else "필터 더보기"
        }
        val fast = findViewById<ToggleButton>(R.id.fast)
        val slow = findViewById<ToggleButton>(R.id.slow)
        val available = findViewById<ToggleButton>(R.id.available)
        val combo = findViewById<ToggleButton>(R.id.combo)
        fun updateButtons() {
            text(R.id.radius).text = "반경 ${filter.radiusText}"
            combo.isChecked = filter.dcCombo
            fast.isChecked = filter.speed == Speed.FAST
            slow.isChecked = filter.speed == Speed.SLOW
            available.isChecked = filter.availableOnly
        }
        fun applyFilter(value: NearbyFilter) {
            filter = value
            updateButtons()
            confirmed?.let(::search)
        }
        updateButtons()
        findViewById<Button>(R.id.radius).setOnClickListener {
            val radii = listOf(500, 1000, 3000, 5000, 10000)
            val labels = radii.map { filter.copy(radiusM = it).radiusText }.toTypedArray()
            AlertDialog.Builder(this).setTitle("검색 반경").setSingleChoiceItems(labels, radii.indexOf(filter.radiusM)) { dialog, index ->
                dialog.dismiss()
                applyFilter(filter.copy(radiusM = radii[index]))
            }.show()
        }
        fast.setOnClickListener { applyFilter(filter.copy(speed = if (fast.isChecked) Speed.FAST else Speed.ALL)) }
        slow.setOnClickListener { applyFilter(filter.copy(speed = if (slow.isChecked) Speed.SLOW else Speed.ALL, dcCombo = false)) }
        combo.setOnClickListener { applyFilter(filter.copy(dcCombo = combo.isChecked,
            speed = if (combo.isChecked && filter.speed == Speed.SLOW) Speed.ALL else filter.speed)) }
        available.setOnClickListener { applyFilter(filter.copy(availableOnly = available.isChecked)) }
        findViewById<Button>(R.id.reset).setOnClickListener { applyFilter(NearbyFilter()) }
        findViewById<Button>(R.id.refresh).setOnClickListener { confirmed?.let(::search) }
        findViewById<Button>(R.id.tab_map).setOnClickListener {
            recommendationMode = false
            listMode = false
            updateViewMode()
        }
        findViewById<Button>(R.id.toggle_view).setOnClickListener {
            recommendationMode = false
            listMode = true
            updateViewMode()
        }
        findViewById<Button>(R.id.top_three).setOnClickListener {
            recommendationMode = true
            updateViewMode()
        }
        updateViewMode()
    }

    private fun updateViewMode() {
        val mapVisible = !listMode && !recommendationMode
        val handlesBack = !mapVisible || mapFullscreen
        if (android.os.Build.VERSION.SDK_INT >= 33 && backRegistered != handlesBack) {
            if (!handlesBack) onBackInvokedDispatcher.unregisterOnBackInvokedCallback(internalBack)
            else onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, internalBack)
            backRegistered = handlesBack
        }
        text(R.id.page_title).text = when { recommendationMode -> "Top-3 추천"; listMode -> "주변 충전소 목록"; else -> "내 주변 충전소" }
        findViewById<View>(R.id.locate).visibility = if (mapVisible) View.VISIBLE else View.GONE
        val pending = candidateName == null && (candidate != confirmed || confirmedName != null)
        findViewById<View>(R.id.search).visibility = if (mapVisible && pending) View.VISIBLE else View.GONE
        if (confirmed == null) {
            val prompt = "출발지를 확인하려면 내 위치를 사용하거나 지도에서 핀을 선택하세요."
            text(R.id.result).text = prompt
            text(R.id.recommend_status).text = prompt
        }
        text(R.id.selection).apply {
            text = if (pending) "선택한 핀 · ${format(candidate)}" else locationMessage
            visibility = if (mapVisible && !mapFullscreen && text.isNotEmpty()) View.VISIBLE else View.GONE
        }
        if (!mapVisible) findViewById<View>(R.id.notice).visibility = View.GONE
        findViewById<View>(R.id.map_panel).visibility = if (mapVisible) View.VISIBLE else View.GONE
        findViewById<View>(R.id.search_chrome).visibility = if (mapFullscreen && mapVisible) View.GONE else View.VISIBLE
        findViewById<View>(R.id.search_navigation).visibility = if (mapFullscreen && mapVisible) View.GONE else View.VISIBLE
        findViewById<View>(R.id.map_list_heading).visibility = if (mapFullscreen) View.GONE else View.VISIBLE
        findViewById<View>(R.id.map_station_list).visibility = if (mapFullscreen) View.GONE else View.VISIBLE
        findViewById<Button>(R.id.map_fullscreen).apply {
            text = if (mapFullscreen) "×" else "⛶"
            contentDescription = if (mapFullscreen) "지도 전체화면 닫기" else "지도 전체화면"
        }
        findViewById<View>(R.id.hint).visibility = if (mapVisible) View.VISIBLE else View.GONE
        findViewById<View>(R.id.station_list).visibility = if (listMode && !recommendationMode) View.VISIBLE else View.GONE
        findViewById<View>(R.id.recommend_panel).visibility = if (recommendationMode) View.VISIBLE else View.GONE
        val active = when { recommendationMode -> R.id.top_three; listMode -> R.id.toggle_view; else -> R.id.tab_map }
        for (tab in listOf(R.id.tab_map, R.id.toggle_view, R.id.top_three)) {
            findViewById<Button>(tab).apply {
                isSelected = tab == active
                setTextColor(getColor(if (tab == active) R.color.surface else R.color.body))
            }
        }
    }

    private fun renderStations() {
        preview?.stations = rows
        stationLabels.forEach { it.remove() }
        stationLabels.clear()
        val layer = liveMap?.labelManager?.layer
        if (layer != null) {
            for (row in rows) {
                val style = LabelStyle.from(stationPin(row, resources.displayMetrics.density))
                val point = row.point ?: continue
                val position = LatLng.from(point.latitude, point.longitude)
                layer.addLabel(LabelOptions.from(row.id, position).setStyles(style).setClickable(true))?.let(stationLabels::add)
            }
        }
        val adapter = object : ArrayAdapter<StationRow>(this, R.layout.station_row, rows) {
                override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                    val card = convertView ?: layoutInflater.inflate(R.layout.station_row, parent, false)
                    val row = getItem(position)!!
                    val distance = String.format(Locale.KOREA, "직선거리 %.2f km", row.meters / 1000.0)
                    val speed = speedLookups[row.id] ?: row.speedText
                    val observed = row.observedLabel?.let { "\n관측 $it" }.orEmpty()
                    card.findViewById<TextView>(R.id.row_name).text = row.name
                    card.findViewById<TextView>(R.id.row_meta).text = "$distance · $speed$observed"
                    if (!recommendationMode && row.needsSpeedLookup && !speedLookups.containsKey(row.id)) {
                        speedLookups[row.id] = null
                        val revision = requestId
                        speedWorker.execute {
                            if (revision != requestId) return@execute
                            val types = try { source.supportedSpeeds(row.id) } catch (_: IOException) { null }
                            runOnUiThread {
                                if (types != null && revision == requestId && !isDestroyed) {
                                    speedLookups[row.id] = types
                                    (findViewById<ListView>(R.id.station_list).adapter as? ArrayAdapter<*>)?.notifyDataSetChanged()
                                }
                            }
                        }
                    }
                    card.findViewById<TextView>(R.id.row_badge).apply {
                        text = row.badge
                        setTextColor(row.status.color)
                    }
                    return card
                }
            }
        findViewById<ListView>(R.id.station_list).adapter = adapter
        findViewById<ListView>(R.id.map_station_list).adapter = adapter
    }

    private fun openPlaceSearch() {
        stopLocation()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val input = SearchView(this).apply {
            isIconified = false
            queryHint = "장소명 또는 주소"
        }
        val status = TextView(this)
        val list = ListView(this)
        content.addView(input)
        content.addView(status)
        val retry = Button(this).apply { text = "다시 시도"; visibility = View.GONE }
        content.addView(retry)
        content.addView(list)
        val dialog = AlertDialog.Builder(this).setTitle("장소 검색").setView(content)
            .setNegativeButton("닫기", null).create()
        var shown = emptyList<Place>()
        var generation = 0
        fun update(query: String) {
            val revision = ++generation
            placeWork.cancel()
            val term = query.trim()
            val history = guestLibrary.history()
            shown = emptyList()
            list.adapter = null
            retry.visibility = View.GONE
            status.text = "검색 중"
            handler.postDelayed({
                if (!dialog.isShowing || revision != generation) return@postDelayed
                if (isDestroyed || isFinishing) return@postDelayed
                placeWork.submit {
                    val results = try {
                        if (term.isEmpty()) (history + source.places("")).distinctBy { it.point }
                        else source.places(term)
                    } catch (_: IOException) { null }
                    runOnUiThread {
                        if (!dialog.isShowing || revision != generation || isDestroyed) return@runOnUiThread
                        retry.visibility = if (results == null) View.VISIBLE else View.GONE
                        shown = results.orEmpty()
                        status.text = when {
                            results == null -> "장소를 불러오지 못했습니다."
                            shown.isEmpty() && term.isEmpty() -> "검색할 장소명이나 주소를 입력하세요."
                            shown.isEmpty() -> "검색 결과 없음 · 다른 장소명이나 주소를 입력하세요."
                            else -> "검색 결과 ${shown.size}곳"
                        }
                        list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, shown.map {
                            val recent = if (term.isEmpty() && it in history) "최근 · " else ""
                            "$recent${it.name}\n${it.address}"
                        })
                    }
                }
            }, 250)
        }
        retry.setOnClickListener { update(input.query.toString()) }
        input.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String): Boolean { input.clearFocus(); return true }
            override fun onQueryTextChange(text: String): Boolean { update(text); return true }
        })
        list.setOnItemClickListener { _, _, position, _ ->
            val place = shown[position]
            guestLibrary.remember(place)
            dialog.dismiss()
            listMode = false
            recommendationMode = false
            updateViewMode()
            stopLocation()
            candidateName = place.name
            candidate = place.point
            renderPin(true)
            search(candidate)
        }
        dialog.setOnDismissListener { placeWork.cancel() }
        update("")
        dialog.show()
        dialog.window?.setLayout(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
    }

    private fun openMyPage() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (28 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        fun action(label: String, run: () -> Unit) {
            val params = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            params.bottomMargin = (10 * resources.displayMetrics.density).toInt()
            page.addView(Button(this).apply {
                text = label
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                val inset = (20 * resources.displayMetrics.density).toInt()
                setPadding(inset, inset / 2, inset, inset / 2)
                setOnClickListener { run() }
            }, params)
        }
        page.addView(TextView(this).apply { text = "비회원 프로필"; textSize = 26f; setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(0, 0, 0, page.paddingBottom) })
        action("로그인 옵션") { showLoginOptions() }
        action("이 기기의 즐겨찾기") { openFavorites() }
        val guide = TextView(this).apply {
            text = "여유·혼잡·만차는 현재 상태입니다. 갱신이 지연되면 정보 확인 필요로 표시합니다. 도착 시 확률은 선택 조건의 충전기가 한 대 이상 이용 가능할 확률입니다."
            visibility = View.GONE
        }
        action("이용 가이드 펼치기 / 접기") { guide.visibility = if (guide.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        page.addView(guide)
        action("위치 권한 설정") { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
        AlertDialog.Builder(this).setTitle("마이페이지").setView(android.widget.ScrollView(this).apply { addView(page) })
            .setNegativeButton("닫기", null).show().window?.setLayout(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
    }

    private fun showLoginOptions() {
        AlertDialog.Builder(this).setTitle("로그인 안내")
            .setMessage("카카오·Google 계정 연결은 준비 중입니다. 현재는 비회원으로 충전소를 검색하고 즐겨찾기를 저장할 수 있습니다.")
            .setPositiveButton("확인", null).show()
    }

    private fun openFavorites() {
        val favorites = guestLibrary.favorites()
        val builder = AlertDialog.Builder(this).setTitle("이 기기의 즐겨찾기").setNegativeButton("닫기", null)
        if (favorites.isEmpty()) {
            builder.setMessage("충전소 상세에서 ☆를 눌러 저장하세요.").show()
            return
        }
        val labels = favorites.map { "${it.name} · 상태 조회 중" }.toMutableList()
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        val details = mutableMapOf<String, StationDetail?>()
        val awaitingPrediction = mutableSetOf<String>()
        val dialog = builder.setAdapter(adapter) { _, index ->
            val bookmark = favorites[index]
            openDetail(details[bookmark.id]?.current?.at(System.currentTimeMillis()) ?: bookmark.pendingRow(), NearbyFilter(), bookmark)
        }.create()
        fun render(now: Long) {
            var changed = false
            favorites.forEachIndexed { index, bookmark ->
                if (!details.containsKey(bookmark.id)) return@forEachIndexed
                val detail = details[bookmark.id]
                val row = detail?.current?.at(now)
                val state = row?.badge ?: "현재 상태 확인 필요"
                val forecast = when {
                    row == null || row.status == Availability.UNKNOWN || detail.predictionExpiresAt?.let { now >= it } == true -> "도착 시 예측 정보 부족"
                    bookmark.id in awaitingPrediction -> "조회 중"
                    else -> detail.forecastLabel
                }
                val label = "${bookmark.name}\n$state · $forecast"
                if (labels[index] != label) {
                    labels[index] = label
                    changed = true
                }
            }
            if (changed) adapter.notifyDataSetChanged()
        }
        val active = java.util.concurrent.atomic.AtomicBoolean(true)
        favoritesTick = ::render
        dialog.setOnDismissListener { active.set(false); favoritesTick = null; favoritesWork.cancel() }
        dialog.show()
        val origin = confirmed
        favoritesWork.submit {
            for (bookmark in favorites) {
                if (!active.get()) break
                val detail = try {
                    source.favoriteDetail(bookmark, origin) { current ->
                        runOnUiThread {
                            if (dialog.isShowing && !isDestroyed) {
                                awaitingPrediction.add(bookmark.id)
                                details[bookmark.id] = current
                                render(System.currentTimeMillis())
                            }
                        }
                    }
                } catch (_: IOException) { null }
                runOnUiThread {
                    if (dialog.isShowing && !isDestroyed) {
                        awaitingPrediction.remove(bookmark.id)
                        details[bookmark.id] = detail
                        render(System.currentTimeMillis())
                    }
                }
            }
        }
    }

    private fun openDetail(row: StationRow) = openDetail(row, filter)

    private fun openDetail(row: StationRow, selectedFilter: NearbyFilter, bookmark: Bookmark? = null) {
        stopLocation()
        detailSheet?.dismiss()
        val sheet = Dialog(this)
        detailSheet = sheet
        sheet.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        sheet.setContentView(R.layout.station_detail)
        fun field(id: Int) = sheet.findViewById<TextView>(id)
        field(R.id.detail_title).text = row.name
        detailObservation = row
        displayedDetail = null
        predictionPending = true
        var destination = row.point
        val favorite = field(R.id.detail_favorite)
        favorite.isEnabled = destination != null
        field(R.id.detail_route).isEnabled = destination != null
        fun updateFavorite() {
            val saved = guestLibrary.favorites().any { it.id == row.id }
            favorite.text = if (saved) "★" else "☆"
            favorite.contentDescription = if (saved) "즐겨찾기 해제" else "즐겨찾기 등록"
        }
        updateFavorite()
        favorite.setOnClickListener {
            guestLibrary.toggle(Bookmark(row.id, row.name, destination ?: return@setOnClickListener))
            updateFavorite()
        }
        field(R.id.detail_condition).text = "충전 조건 · ${selectedFilter.title}"
        field(R.id.detail_current).text = "현재 상태\n${keepTogether(row.badge)}"
        field(R.id.detail_current).setTextColor(row.status.color)
        val forecast = field(R.id.detail_forecast)
        forecast.text = "도착 시\n조회 중"
        field(R.id.detail_help).setOnClickListener {
            AlertDialog.Builder(this).setTitle("도착 시 가용 확률이란?")
                .setMessage("지금 출발해 이 충전소에 도착하는 시각에, 선택한 조건의 충전기가 한 대 이상 비어 있을 확률입니다.\n\n" +
                    "• 도착 시각: 카카오 길찾기의 차량 이동 시간\n" +
                    "• 실시간 상태: 환경공단이 5분마다 갱신하는 최근 30분 충전기 상태\n" +
                    "• 과거 패턴: 요일·시간대별 이 충전소의 점유 이력\n\n" +
                    "이 정보로 학습한 모델(LightGBM)이 계산합니다.")
                .setPositiveButton("확인", null).show()
        }
        field(R.id.detail_route).setOnClickListener {
            val point = destination ?: return@setOnClickListener
            openRoute(row.name, point)
        }
        val extraToggle = field(R.id.detail_extra_toggle)
        extraToggle.setOnClickListener {
            val extra = sheet.findViewById<View>(R.id.detail_extra)
            val opening = extra.visibility != View.VISIBLE
            extra.visibility = if (opening) View.VISIBLE else View.GONE
            extraToggle.text = if (opening) "추가 정보 접기" else "추가 정보 보기"
        }
        val unitToggle = field(R.id.detail_toggle_units)
        unitToggle.setOnClickListener {
            val units = field(R.id.detail_units)
            val opening = units.visibility != View.VISIBLE
            units.visibility = if (opening) View.VISIBLE else View.GONE
            unitToggle.text = if (opening) "충전기별 상태 접기" else "충전기별 상태 보기"
        }
        field(R.id.detail_close).setOnClickListener { sheet.dismiss() }
        sheet.setOnDismissListener {
            if (detailSheet === sheet) {
                detailSheet = null
                detailWork.cancel()
            }
        }
        sheet.show()
        sheet.window?.apply {
            setGravity(Gravity.BOTTOM)
            setLayout(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        fun bindCurrent(detail: StationDetail) {
            val now = System.currentTimeMillis()
            val current = (detail.current ?: row).at(now)
            detailObservation = current
            displayedDetail = detail
            destination = current.point
            favorite.isEnabled = destination != null
            field(R.id.detail_route).isEnabled = destination != null
            field(R.id.detail_location).text = "${detail.address ?: "주소 정보 없음"} · ${detail.speedText ?: row.speedText}"
            renderObservation(sheet, current, detail, now)
            field(R.id.detail_specs).text = detail.asOf.takeIf { it.isNotBlank() }?.let { "관측 기준  ${koreanTime(it)} (한국시간)" } ?: "관측 시각 미제공"
            unitToggle.visibility = View.VISIBLE
            extraToggle.visibility = View.VISIBLE
            for ((name, value) in listOf("이용 제한" to detail.restrictions, "운영 시간" to detail.hours, "운영사" to detail.operator, "문의 전화" to detail.phone, "커넥터" to detail.connector,
                    "출력" to detail.output, "충전 요금" to detail.chargingRate,
                    "주차 요금" to detail.parkingFee)) {
                val primary = name == "이용 제한" || name == "운영 시간"
                val table = sheet.findViewById<LinearLayout>(if (primary && !value.isNullOrBlank()) R.id.detail_table else R.id.detail_extra)
                val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; minimumHeight = (44 * resources.displayMetrics.density).toInt() }
                line.addView(TextView(this).apply { text = name }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                line.addView(TextView(this).apply { text = value ?: "정보 없음" }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 2f))
                table.addView(line)
            }
        }
        val origin = confirmed
        detailWork.submit {
            val publishCurrent: (StationDetail) -> Unit = { current ->
                runOnUiThread {
                    if (!isDestroyed && sheet.isShowing && detailSheet === sheet) bindCurrent(current)
                }
            }
            var unsupported = false
            val detail = try {
                if (bookmark != null) source.favoriteDetail(bookmark, origin, publishCurrent)
                else source.detail(row, selectedFilter, origin, publishCurrent)
            } catch (_: UnsupportedFilter) {
                unsupported = true
                null
            } catch (_: IOException) { null }
            runOnUiThread {
                if (isDestroyed || !sheet.isShowing || detailSheet !== sheet) return@runOnUiThread
                predictionPending = false
                if (detail == null) {
                    forecast.text = "도착 시\n예측 정보 부족"
                    field(R.id.detail_specs).apply {
                        text = if (unsupported) "지원하지 않는 조건 · 닫고 필터를 변경하세요." else "상세 조회 실패 · 다시 시도"
                        setOnClickListener { if (unsupported) sheet.dismiss() else openDetail(row, selectedFilter, bookmark) }
                    }
                    return@runOnUiThread
                }
                if (displayedDetail == null) bindCurrent(detail)
                displayedDetail = detail
                detailObservation = detail.current ?: row
                field(R.id.detail_specs).text = detail.asOf.takeIf { it.isNotBlank() }?.let { "관측 기준  ${koreanTime(it)} (한국시간)" } ?: "관측 시각 미제공"
                renderObservation(sheet, (detail.current ?: row).at(System.currentTimeMillis()), detail, System.currentTimeMillis())
            }
        }
    }

    /**
     * 길안내: 카카오맵 앱이 있으면 자동차 길찾기로 바로 열고, 없으면 앱 안에서 카카오맵 웹 길찾기를 보여준다.
     * (국내에서는 구글 지도 자동차 길안내가 지원되지 않아 카카오맵을 우선한다)
     */
    private fun openRoute(name: String, to: SearchPoint) {
        val from = confirmed
        val start = from?.let { "sp=${it.latitude},${it.longitude}&" }.orEmpty()
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("kakaomap://route?${start}ep=${to.latitude},${to.longitude}&by=CAR")))
            return
        } catch (_: android.content.ActivityNotFoundException) { /* 앱이 없으면 웹으로 */ }
        val target = Uri.encode(name) + ",${to.latitude},${to.longitude}"
        val url = if (from != null) "https://map.kakao.com/link/by/car/" + Uri.encode(confirmedName ?: "출발지") +
            ",${from.latitude},${from.longitude}/$target" else "https://map.kakao.com/link/to/$target"
        val dialog = Dialog(this, android.R.style.Theme_Material_Light_NoActionBar)
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        bar.addView(TextView(this).apply {
            text = "길안내 · $name"
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.ink))
        }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(Button(this).apply {
            text = "닫기"
            setOnClickListener { dialog.dismiss() }
        })
        val web = android.webkit.WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : android.webkit.WebViewClient() {
                override fun shouldOverrideUrlLoading(view: android.webkit.WebView, request: android.webkit.WebResourceRequest): Boolean {
                    val scheme = request.url.scheme
                    return scheme != "http" && scheme != "https"   // 앱 설치 유도 링크(intent:, kakaomap:)는 무시
                }
            }
            loadUrl(url)
        }
        page.addView(bar)
        page.addView(web, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        dialog.setContentView(page)
        dialog.setOnDismissListener { web.destroy() }
        dialog.show()
    }

    private fun selectPin(point: SearchPoint) {
        stopLocation()
        candidateName = null
        candidate = point
        renderPin(false)
        updateViewMode()
    }

    private fun renderPin(recenter: Boolean) {
        locationMessage = ""
        preview?.apply {
            if (recenter) center = candidate
            pin = candidate
            invalidate()
        }
        liveMap?.let { map ->
            val position = LatLng.from(candidate.latitude, candidate.longitude)
            marker?.remove()
            marker = map.labelManager?.layer?.addLabel(LabelOptions.from(position)
                .setStyles(LabelStyle.from(android.R.drawable.ic_menu_mylocation)))
            if (recenter) map.moveCamera(CameraUpdateFactory.newCenterPosition(position))
        }
    }

    private fun locate() {
        if (checkSelfPermission(ACCESS_COARSE_LOCATION) != PERMISSION_GRANTED &&
            checkSelfPermission(ACCESS_FINE_LOCATION) != PERMISSION_GRANTED) {
            requestPermissions(arrayOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION), 1)
        } else startLocation()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code != 1) return
        if (results.any { it == PERMISSION_GRANTED }) startLocation()
        else locationUnavailable()
    }

    @Suppress("DEPRECATION")
    private fun startLocation() {
        stopLocation()
        val callback = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (listener !== this) return
                stopLocation()
                candidateName = "내 위치"
                candidate = SearchPoint(location.latitude, location.longitude)
                renderPin(true)
                search(candidate)
            }
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        listener = callback
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        var started = false
        for (provider in providers) {
            if (provider == LocationManager.GPS_PROVIDER && checkSelfPermission(ACCESS_FINE_LOCATION) != PERMISSION_GRANTED) continue
            try {
                if (manager.isProviderEnabled(provider)) {
                    manager.requestSingleUpdate(provider, callback, Looper.getMainLooper())
                    started = true
                }
            } catch (_: SecurityException) { /* Permission changed while checking providers. */ }
        }
        if (started) {
            locationMessage = "현재 위치 확인 중 · 핀을 직접 선택할 수도 있습니다."
            updateViewMode()
            handler.postDelayed(timeout, 12000)
        } else locationUnavailable()
    }

    private fun locationUnavailable() {
        stopLocation()
        locationMessage = "현재 위치 확인 불가 · 장소를 검색하거나 핀을 선택하세요."
        updateViewMode()
    }

    private fun stopLocation() {
        handler.removeCallbacks(timeout)
        listener?.let {
            try { manager.removeUpdates(it) } catch (_: SecurityException) { }
        }
        listener = null
    }

    private fun search(point: SearchPoint) {
        lastSearchAt = System.currentTimeMillis()
        val moved = confirmed != null && confirmed != point
        val sameQuery = confirmed == point && requestedFilter == filter
        val delay = if (confirmed != null && !sameQuery) 180L else 0L
        if (candidate == point) confirmedName = candidateName
        confirmed = point
        requestedFilter = filter
        findViewById<View>(R.id.notice).visibility = View.GONE
        updateViewMode()
        val id = ++requestId
        val queryFilter = filter
        if (!sameQuery) {
            nearbyResult = null
            recommendationResult = null
            speedLookups.clear()
            rows = emptyList()
            renderStations()
            findViewById<LinearLayout>(R.id.recommend_cards).removeAllViews()
            findViewById<View>(R.id.recommend_panel).scrollTo(0, 0)
        }
        nearbyNotice = if (nearbyResult == null) "주변 조회 중" else "갱신 중 · 이전 결과 표시"
        recommendationNotice = if (recommendationResult == null) "추천 조회 중" else "갱신 중 · 이전 추천 표시"
        updateNearbySummary()
        updateRecommendationSummary()
        findViewById<View>(R.id.nearby_loading).visibility = if (nearbyResult == null) View.VISIBLE else View.GONE
        nearbyWork.submit(delay) {
            var failure = "조회 실패 · 새로고침으로 다시 시도하세요."
            val result = try { source.nearby(point, queryFilter) } catch (_: UnsupportedFilter) {
                failure = "지원하지 않는 충전 조건 · 필터를 변경하세요."
                null
            } catch (_: IOException) { null }
            runOnUiThread {
                if (id == requestId && !isDestroyed && !isFinishing) {
                    if (result != null) {
                        nearbyResult = result
                        rows = result.rows
                        speedLookups.clear()
                        renderStations()
                        recommendationResult?.let(::showArrivalWarning)
                    }
                    nearbyNotice = if (result != null) "" else failure + if (nearbyResult != null) " · 이전 결과 표시" else ""
                    findViewById<View>(R.id.nearby_loading).visibility = View.GONE
                    updateNearbySummary()
                    if (result == null && getString(R.string.wattup_api_base_url).isNotBlank() &&
                        getSystemService(android.net.ConnectivityManager::class.java)?.activeNetwork == null) {
                        AlertDialog.Builder(this).setMessage("네트워크 연결 상태를 확인해 주세요.")
                            .setPositiveButton("다시 시도") { _, _ -> confirmed?.let(::search) }
                            .setNegativeButton("닫기", null).show()
                    }
                }
            }
        }
        recommendationWork.submit(delay) {
            var failure = "추천 조회 실패 · 새로고침으로 다시 시도하세요."
            val result = try { source.recommendations(point, queryFilter) } catch (_: UnsupportedFilter) {
                failure = "추천을 지원하지 않는 조건 · 필터를 변경하세요."
                null
            } catch (_: IOException) { null }
            runOnUiThread {
                if (id != requestId || isDestroyed || isFinishing) return@runOnUiThread
                if (result != null) {
                    recommendationNotice = ""
                    val updated = result.at(System.currentTimeMillis(), queryFilter.availableOnly)
                    recommendationResult = updated
                    renderRecommendations(updated)
                } else {
                    recommendationNotice = failure + if (recommendationResult != null) " · 이전 추천 표시" else ""
                    updateRecommendationSummary()
                }
                if (moved && result != null && !listMode && !recommendationMode) {
                    val notice = text(R.id.notice)
                    notice.text = "새 위치의 Top-3 갱신 · 보기"
                    notice.visibility = View.VISIBLE
                    notice.setOnClickListener { recommendationMode = true; updateViewMode() }
                    notice.postDelayed({ if (id == requestId) notice.visibility = View.GONE }, 6000)
                }
            }
        }
    }

    private fun updateRecommendationSummary() {
        val result = recommendationResult
        if (result == null) {
            text(R.id.recommend_status).text = recommendationNotice
            return
        }
        val count = if (result.items.isEmpty()) "표시할 추천 없음 · 반경이나 필터를 변경해 주세요." else "추천 ${result.items.size}곳"
        val extra = listOfNotNull(result.totalCandidates?.takeIf { it != result.items.size }?.let { "전체 후보 ${it}곳" }) + result.warnings
        text(R.id.recommend_status).text = (listOf("${result.method} · $count") + extra + listOf(recommendationNotice).filter { it.isNotBlank() }).joinToString("\n")
    }

    private fun renderRecommendations(result: Recommendations) {
        val cards = findViewById<LinearLayout>(R.id.recommend_cards)
        cards.removeAllViews()
        updateRecommendationSummary()
        val reasons = recommendationReasons(result.items)
        result.items.forEachIndexed { index, item ->
            val card = layoutInflater.inflate(R.layout.recommendation_card, cards, false)
            if (index == 0) {
                card.findViewById<View>(R.id.card_body).setBackgroundResource(R.drawable.recommend_hero)
                listOf(R.id.card_title, R.id.card_state, R.id.card_forecast, R.id.card_reason).forEach { id ->
                    card.findViewById<TextView>(id).setTextColor(getColor(R.color.surface))
                }
                card.findViewById<ProgressBar>(R.id.card_gauge).progressDrawable = getDrawable(R.drawable.gauge_hero)
            }
            val row = item.row
            card.findViewById<TextView>(R.id.card_title).apply {
                text = "${item.rank}위 · ${row.name}"
                textSize = 19f
            }
            val quality = if (getString(R.string.wattup_api_base_url).isNotBlank() && row.asOf.isEmpty()) " · 관측 시각 미제공" else ""
            card.findViewById<TextView>(R.id.card_state).text =
                travelText(item.etaSeconds, item.roadDistanceM, row.meters) + " · " + keepTogether(item.detail.output ?: "출력 정보 없음") +
                    "\n" + keepTogether(row.badge) + quality
            card.findViewById<TextView>(R.id.card_forecast).text = item.detail.forecastLabel
            card.findViewById<ProgressBar>(R.id.card_gauge).apply {
                val percent = item.detail.percent
                if (percent == null) visibility = View.GONE else progress = percent
            }
            card.findViewById<TextView>(R.id.card_reason).text = reasons[index]
            card.findViewById<View>(R.id.card_body).setOnClickListener { openDetail(row.at(System.currentTimeMillis())) }
            cards.addView(card)
        }
        showArrivalWarning(result)
    }

    /** 이동 시간이 있으면 "차로 약 N분 · 도로 X km", 없으면 직선거리. */
    private fun travelText(etaSeconds: Int?, roadM: Int?, straightM: Int): String = if (etaSeconds != null) {
        val minutes = maxOf(1, (etaSeconds + 30) / 60)
        val road = roadM?.let { String.format(Locale.KOREA, " · 도로 %.1f km", it / 1000.0) }.orEmpty()
        keepTogether("차로 약 ${minutes}분") + keepTogether(road)
    } else keepTogether(String.format(Locale.KOREA, "직선거리 %.2f km", straightM / 1000.0))

    /**
     * 순위마다 다른 추천 이유. 세 곳을 서로 비교해 그 충전소만의 강점(확률·이동 시간·빈 대수·출력)을 고른다.
     * 예측이 없는 후보는 서버가 준 설명을 그대로 쓴다.
     */
    private fun recommendationReasons(items: List<Recommendation>): List<String> {
        fun <T : Comparable<T>> uniqueBest(value: (Recommendation) -> T?, highest: Boolean): Recommendation? {
            val known = items.mapNotNull { item -> value(item)?.let { item to it } }
            if (known.size < 2) return null
            val best = if (highest) known.maxOf { it.second } else known.minOf { it.second }
            return known.filter { it.second == best }.singleOrNull()?.first
        }
        val bestProbability = uniqueBest({ it.detail.percent }, true)
        val fastest = uniqueBest({ it.etaSeconds }, false)
        val mostFree = uniqueBest({ it.row.available.takeIf { n -> n >= 2 && !it.row.staleObservation } }, true)
        val strongest = uniqueBest({ it.detail.output?.substringBefore(" ")?.split("/")?.mapNotNull { kw -> kw.trim().toDoubleOrNull() }?.maxOrNull() }, true)
        return items.map { item ->
            if (item.detail.percent == null) return@map item.reason
            val facts = mutableListOf<String>()
            if (item === bestProbability) facts += "도착 시 쓸 수 있을 확률이 가장 높아요"
            if (item === fastest) facts += "가장 빨리 도착해요(차로 약 ${maxOf(1, (item.etaSeconds!! + 30) / 60)}분)"
            if (item === mostFree) facts += "지금 ${item.row.available}대가 비어 있어요"
            if (item === strongest) facts += "세 곳 중 출력이 가장 높아요(${item.detail.output})"
            if (facts.isEmpty()) {
                val first = items.first().detail.percent
                facts += when {
                    item.rank == 1 -> "확률·이동 시간·빈 대수·출력을 합친 점수가 가장 높아요"
                    first != null && first - item.detail.percent!! <= 3 -> "1위만큼 도착 시 쓸 수 있을 확률이 높아요"
                    else -> "1위가 막힐 때 갈 만한 가까운 대안이에요"
                }
            }
            "추천 이유 · " + facts.take(2).joinToString(" · ")
        }
    }

    /**
     * '지금 비어 있다'와 '도착했을 때 쓸 수 있다'가 갈리는 근처 충전소를 함께 보여준다.
     * Top-3 밖에서 지금 빈 자리가 있는 가까운 곳 4군데의 도착 확률을 받아, 50% 미만인 곳이 있으면 경고 카드로 표시한다.
     * 주변 목록과 추천은 따로 도착하므로, 둘 중 늦게 온 쪽에서 한 번만 조회한다.
     */
    private fun showArrivalWarning(result: Recommendations) {
        val warning = arrivalWarning
        if (warning != null && warningRevision == requestId) {
            addWarningCard(warning.first, warning.second)
            return
        }
        val origin = confirmed ?: return
        if (warningRequestedFor == requestId) return
        val shown = result.items.map { it.row.id }.toSet()
        val queryFilter = filter
        val candidates = rows.filter { it.id !in shown && it.available > 0 && !it.staleObservation &&
            it.status != Availability.UNKNOWN }.sortedBy { it.meters }.take(4)
        if (candidates.isEmpty() || result.items.none { it.detail.percent != null }) return
        val revision = requestId
        warningRequestedFor = revision
        arrivalWorker.execute {
            // 후보 몇 곳을 동시에 조회한다(목록의 지원 종류 조회와 줄을 서지 않도록 별도 스레드 사용)
            val checked = candidates.map { row ->
                arrivalWorker.submit<Pair<StationRow, Arrival>?> {
                    try { source.arrival(row, queryFilter, origin)?.let { row to it } } catch (_: IOException) { null }
                }
            }.mapNotNull { future ->
                try { future.get(20, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) { null }
            }
            if (revision != requestId) return@execute
            val worst = checked.minByOrNull { it.second.probability }?.takeIf { it.second.probability < 0.5 } ?: return@execute
            runOnUiThread {
                if (revision != requestId || isDestroyed) return@runOnUiThread
                arrivalWarning = worst
                warningRevision = revision
                if (recommendationResult != null) addWarningCard(worst.first, worst.second)
            }
        }
    }

    private fun addWarningCard(row: StationRow, arrival: Arrival) {
        if (recommendationResult?.items?.any { it.row.id == row.id } == true) return
        val cards = findViewById<LinearLayout>(R.id.recommend_cards)
        val percent = (arrival.probability * 100).toInt().coerceIn(1, 99)
        val card = layoutInflater.inflate(R.layout.recommendation_card, cards, false)
        card.findViewById<View>(R.id.card_body).setBackgroundResource(R.drawable.warning_card)
        card.findViewById<TextView>(R.id.card_title).text = "지금 비어 있지만 주의 · ${row.name}"
        card.findViewById<TextView>(R.id.card_state).text =
            travelText(arrival.etaSeconds, null, row.meters) + "\n" + keepTogether("현재 ${row.badge}")
        card.findViewById<TextView>(R.id.card_forecast).text =
            "도착 시 가용 확률 $percent%" + (arrival.targetAt?.let { "\n도착 예정 ${koreanClock(it)}" } ?: "")
        card.findViewById<ProgressBar>(R.id.card_gauge).apply {
            progressDrawable = getDrawable(R.drawable.gauge_warning)
            progress = percent
        }
        card.findViewById<TextView>(R.id.card_reason).text =
            "지금은 빈 자리가 있지만, 도착할 즈음에는 다른 차가 먼저 쓸 가능성이 높아 추천에서 뺐어요."
        card.findViewById<View>(R.id.card_body).setOnClickListener { openDetail(row.at(System.currentTimeMillis())) }
        cards.addView(card)
    }

    @Deprecated("Android Activity back navigation")
    override fun onBackPressed() {
        if (mapFullscreen || recommendationMode || listMode) returnToPreviousView() else super.onBackPressed()
    }

    private fun returnToPreviousView() {
        if (mapFullscreen) mapFullscreen = false else if (recommendationMode) recommendationMode = false else listMode = false
        updateViewMode()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("guest", guest)
        outState.putString("candidateName", candidateName)
        outState.putString("confirmedName", confirmedName)
        outState.putInt("radiusM", filter.radiusM)
        outState.putString("speed", filter.speed.name)
        outState.putBoolean("availableOnly", filter.availableOnly)
        outState.putBoolean("dcCombo", filter.dcCombo)
        outState.putBoolean("listMode", listMode)
        outState.putBoolean("mapFullscreen", mapFullscreen)
        outState.putBoolean("recommendationMode", recommendationMode)
        outState.putDouble("lat", candidate.latitude)
        outState.putDouble("lon", candidate.longitude)
        confirmed?.let {
            outState.putDouble("queryLat", it.latitude)
            outState.putDouble("queryLon", it.longitude)
        }
    }

    override fun onResume() { super.onResume(); mapView?.resume(); freshnessTick.run() }
    override fun onPause() { handler.removeCallbacks(freshnessTick); mapView?.pause(); super.onPause() }
    override fun onStop() {
        if (listener != null) locationUnavailable()
        super.onStop()
    }
    override fun onDestroy() {
        detailSheet?.dismiss()
        stopLocation()
        speedWorker.shutdownNow()
        arrivalWorker.shutdownNow()
        nearbyWork.close()
        recommendationWork.close()
        detailWork.close()
        placeWork.close()
        favoritesWork.close()
        super.onDestroy()
    }

    private companion object {
        const val AUTO_REFRESH_MS = 5 * 60 * 1000L
    }
}
