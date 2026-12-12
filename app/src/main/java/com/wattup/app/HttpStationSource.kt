package com.wattup.app

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

internal class UnsupportedFilter : IOException("지원하지 않는 충전 조건")

/** Public Spring Boot API. The base URL includes /api. */
internal class HttpStationSource(private val base: String, private val now: () -> Long = System::currentTimeMillis,
    private val allowLocalHttp: Boolean = false,
    private val connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }
) : StationSource {
    override val description = "실시간 상태"
    /**
     * 서버 시각 - 기기 시각(ms). 관측 시각(asOf)은 서버 기준이라, 기기·에뮬레이터 시계가 몇 분만 어긋나도
     * 모든 충전소가 '정보 확인 필요'로 보였다. 응답의 Date 헤더로 차이를 맞춘다.
     */
    @Volatile internal var clockOffset = 0L
    private fun serverNow() = now() + clockOffset
    /** 서버 기준 관측 시각 + 10분을 기기 시계 기준 만료 시각으로 바꾼다. */
    private fun expiry(observed: Long?) = observed?.plus(600000L - clockOffset)
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun <T> get(path: String, params: Map<String, String>, decode: (JSONObject) -> T): T {
        val localHttp = allowLocalHttp && URL(base).let { it.protocol == "http" && it.host in setOf("10.0.2.2", "127.0.0.1", "localhost") }
        if (!localHttp && !base.startsWith("https://")) throw IOException("HTTPS 서버 주소 설정 필요")
        val query = params.entries.joinToString("&") { encode(it.key) + "=" + encode(it.value) }
        val connection = connect(URL(base.trimEnd('/') + path + "?" + query))
        try {
            LatestWork.track(connection)
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 4000
            // ETA requests include the server's route budget and AI retries.
            connection.readTimeout = if (path == "/recommendations" || path.endsWith("/prediction")) 25000 else 6000
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            if (connection.responseCode == 422) throw UnsupportedFilter()
            if (connection.responseCode !in 200..299) throw IOException("HTTP ${connection.responseCode}")
            connection.date.takeIf { it > 0 }?.let { clockOffset = it - now() }
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { decode(JSONObject(it.readText())) }
        } catch (e: JSONException) {
            throw IOException("응답 형식 오류", e)
        } finally {
            LatestWork.release(connection)
            connection.disconnect()
        }
    }

    private fun JSONObject.optional(key: String) = if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }
    private fun JSONObject.items(key: String = "items"): List<JSONObject> {
        val array = getJSONArray(key)
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    private fun query(point: SearchPoint, filter: NearbyFilter) = mutableMapOf(
        "latitude" to point.latitude.toString(), "longitude" to point.longitude.toString(),
        "radiusM" to filter.radiusM.toString(), "profile" to filter.profile, "availableOnly" to filter.availableOnly.toString()
    ).apply { if (filter.speed == Speed.FAST) put("minOutputKw", "50") }

    private fun fresh(time: String, flag: String) =
        flag == "FRESH" && instant(time)?.let { serverNow() - it in -60000L until 600000L } == true

    private fun JSONObject.count(key: String) = optInt(key, -1).takeIf { it >= 0 }

    private fun speedText(station: JSONObject): String? {
        val speeds = station.optJSONArray("supportedSpeeds")
        val labels = (0 until (speeds?.length() ?: 0)).mapNotNull { index ->
            when (speeds?.optString(index)) {
                "FAST" -> "급속"
                "SLOW" -> "완속"
                else -> null
            }
        }.distinct()
        return if (labels.isEmpty()) station.optional("supportedSpeedText") else labels.joinToString(" · ")
    }

    private fun chargerSpeeds(chargers: List<JSONObject>): String? {
        val labels = mutableListOf<String>()
        if (chargers.any { it.optDouble("outputKw") >= 50 }) labels += "급속"
        if (chargers.any { it.optString("typeCode") == "02" }) labels += "완속"
        return labels.joinToString(" · ").ifBlank { null }
    }

    override fun supportedSpeeds(stationId: String): String? =
        get("/charging-stations/" + encode(stationId) + "/chargers", emptyMap()) { response ->
            if (response.optString("stationId") == stationId) chargerSpeeds(response.items()) else null
        }

    private fun validCounts(current: JSONObject, requireTotal: Boolean): Boolean {
        val keys = listOf("availableCount", "chargingCount", "otherCount", "unknownCount")
        fun valid(key: String): Boolean {
            val value = current.opt(key) as? Number ?: return false
            return value.toDouble() in 0.0..Int.MAX_VALUE.toDouble() && value.toDouble() == value.toInt().toDouble()
        }
        if (!valid("availableCount") || (requireTotal && !valid("totalCount"))) return false
        val present = keys.filterNot(current::isNull)
        if (present.any { !valid(it) }) return false
        if (current.isNull("totalCount")) return true
        if (!valid("totalCount")) return false
        val sum = present.sumOf { current.getLong(it) }
        val total = current.getLong("totalCount")
        return sum <= total && (present.size < keys.size || sum == total)
    }

    private fun availability(current: JSONObject, isFresh: Boolean): Availability =
        availabilityOf(current.optInt("availableCount", 0), current.optInt("totalCount", 0),
            current.optInt("chargingCount", -1), current.optInt("unknownCount"), isFresh)

    override fun places(query: String): List<Place> {
        if (query.isBlank()) return emptyList()
        return get("/locations/search", mapOf("query" to query, "limit" to "5")) { response ->
            response.items().map { Place(it.getString("name"), it.optString("address"),
                SearchPoint(it.getDouble("latitude"), it.getDouble("longitude"))) }
        }
    }

    override fun nearby(point: SearchPoint, filter: NearbyFilter): NearbyResult =
        get("/charging-stations", query(point, filter)) { response ->
            val rows = response.items().map { s ->
                val c = s.getJSONObject("current")
                if (c.getString("profile") != filter.profile) throw IOException("충전 조건 불일치")
                val available = c.optInt("availableCount", 0)
                val time = s.optional("asOf").orEmpty()
                val isFresh = fresh(time, s.getString("freshness"))
                val reliable = validCounts(c, requireTotal = true)
                val state = availability(c, isFresh && reliable)
                val supported = speedText(s)
                StationRow(s.getString("stationId"), stationName(s.getString("name")),
                    SearchPoint(s.getDouble("latitude"), s.getDouble("longitude")),
                    s.getInt("straightDistanceM"), supported ?: when {
                        c.optInt("totalCount", 0) == 0 -> "지원 종류 정보 없음"
                        filter.speed == Speed.FAST -> "급속 조건 일치"
                        filter.speed == Speed.SLOW -> "완속 조건 일치"
                        filter.dcCombo -> "DC콤보 조건 일치"
                        else -> "지원 종류 정보 없음"
                    }, available, c.optInt("totalCount", 0), state, time, expiry(instant(time)),
                    c.count("chargingCount"), c.count("otherCount"), c.count("unknownCount"), staleObservation = !isFresh,
                    countsReliable = reliable, needsSpeedLookup = supported == null)
            }.filter { !filter.availableOnly || (it.available > 0 && it.status != Availability.UNKNOWN) }
            NearbyResult(rows, response.count("total"))
        }

    private fun prediction(p: JSONObject?, row: StationRow, filter: NearbyFilter, observationTimeMissing: Boolean = false): Double? {
        if ((row.status == Availability.UNKNOWN && !observationTimeMissing) || filter.speed == Speed.FAST ||
            p?.optString("status") != "OK" ||
            !fresh(p.optString("asOf"), "FRESH")) return null
        if (arrivalTime(p) == null) return null
        return p.optDouble("probability").takeIf { it in 0.0..1.0 }
    }

    override fun detail(row: StationRow, filter: NearbyFilter, origin: SearchPoint?, onCurrent: (StationDetail) -> Unit): StationDetail {
        val path = "/charging-stations/" + encode(row.id)
        val params = mapOf("profile" to filter.profile)
        val station = get(path, params) { it }
        if (station.optString("stationId") != row.id) throw IOException("충전소 불일치")
        val location = station.optJSONObject("location")
        val located = if (location != null && !location.isNull("latitude") && !location.isNull("longitude"))
            row.copy(point = SearchPoint(location.getDouble("latitude"), location.getDouble("longitude"))) else row
        val current = if (filter.speed == Speed.FAST) {
            located.copy(status = Availability.UNKNOWN, countsReliable = false,
                asOf = "", expiresAt = null, staleObservation = false)
        } else getCurrentRow(station, located, filter)
        val chargers = station.optJSONArray("chargers")
        val units = (0 until (chargers?.length() ?: 0)).mapNotNull { chargers?.optJSONObject(it) }
        val selected = units.filter { charger ->
                val type = charger.optString("typeCode")
                (!filter.dcCombo || type in setOf("04","05","06","08","10")) &&
                    (filter.speed != Speed.SLOW || type == "02") &&
                    (filter.speed != Speed.FAST || charger.optDouble("outputKw") >= 50)
            }
        val detail = StationDetail(current.asOf, null, null,
            selected.mapNotNull { c -> c.optional("connector")?.let { connectorLabel(c.optString("typeCode"), it) } }.distinct().joinToString(" · ").ifEmpty { null },
            selected.mapNotNull { it.optional("outputKw")?.let(::kw) }.distinct().joinToString(" / ").takeIf { it.isNotEmpty() }?.plus(" kW"),
            station.optional("address"), station.optional("feeInfo"), station.optJSONObject("parkingInfo")?.let { if (it.isNull("free")) null else if (it.getBoolean("free")) "무료 주차" else "무료 주차 아님" } ?: station.optional("parkingInfo"), station.optional("operatingHours"), current,
            station.optional("usageRestrictions"), station.optJSONObject("operator")?.optional("name"),
            station.optJSONObject("operator")?.optional("phone"), selected.map {
                val observed = it.optional("asOf")
                val status = if (observed == null || !fresh(observed, it.optString("freshness", "FRESH"))) "정보 확인 필요" else when (it.optString("status")) {
                    "AVAILABLE" -> "이용 가능"
                    "CHARGING" -> "충전 중"
                    "UNAVAILABLE" -> "사용 불가"
                    "OTHER" -> "기타 상태"
                    else -> "정보 확인 필요"
                }
                val power = it.optional("outputKw")?.let(::kw)?.plus(" kW") ?: "출력 정보 없음"
                ChargerObservation("${it.optional("chargerId") ?: "ID 정보 없음"} · ${connectorLabel(it.optString("typeCode"), it.optional("connector"))} · $power",
                    status, observed, expiry(observed?.let(::instant)))
            }, speedText(station) ?: chargerSpeeds(units))
        if (filter.speed == Speed.FAST) {
            onCurrent(detail)
            val point = located.point ?: return detail
            val filtered = try {
                nearby(point, filter.copy(availableOnly = false)).rows.find { it.id == row.id }
            } catch (_: IOException) { null } ?: return detail
            return detail.copy(current = filtered, asOf = filtered.asOf)
        }
        if (current.status == Availability.UNKNOWN) return detail
        onCurrent(detail)
        if (origin == null) return detail
        val p = try {
            get("$path/prediction", params + mapOf("mode" to "ARRIVAL_ETA",
                "originLatitude" to origin.latitude.toString(), "originLongitude" to origin.longitude.toString())) {
                if (it.optString("stationId") == row.id && it.optString("profile") == filter.profile &&
                    it.optString("mode") == "ARRIVAL_ETA") it.optJSONObject("prediction") else null
            }
        } catch (_: IOException) { null }
        val probability = prediction(p, current, filter)
        return detail.copy(probability = probability, targetAt = arrivalTime(p),
            predictionExpiresAt = expiry(p?.optional("asOf")?.let(::instant)))
    }

    override fun arrival(row: StationRow, filter: NearbyFilter, origin: SearchPoint): Arrival? {
        if (filter.speed == Speed.FAST || row.status == Availability.UNKNOWN) return null
        val params = mapOf("profile" to filter.profile, "mode" to "ARRIVAL_ETA",
            "originLatitude" to origin.latitude.toString(), "originLongitude" to origin.longitude.toString())
        val p = get("/charging-stations/" + encode(row.id) + "/prediction", params) {
            if (it.optString("stationId") == row.id && it.optString("profile") == filter.profile) it.optJSONObject("prediction") else null
        } ?: return null
        val probability = prediction(p, row, filter) ?: return null
        return Arrival(probability, arrivalTime(p), p.count("etaSeconds"))
    }

    private fun arrivalTime(p: JSONObject?): String? =
        p?.optional("requestedArrivalAt")?.takeIf { instant(it) != null }

    private fun getCurrentRow(station: JSONObject, row: StationRow, filter: NearbyFilter): StationRow {
        val counts = station.optJSONObject("current") ?: throw IOException("현재 상태 누락")
        if (counts.optString("profile") != filter.profile) throw IOException("충전 조건 불일치")
        return try {
            val time = station.optional("asOf").orEmpty()
            val isFresh = fresh(time, station.getString("freshness"))
            val reliable = validCounts(counts, requireTotal = true)
            row.copy(asOf = time, expiresAt = expiry(instant(time)), available = counts.optInt("availableCount", 0), total = counts.count("totalCount"),
                status = availability(counts, isFresh && reliable), countsReliable = reliable, staleObservation = !isFresh,
                charging = counts.count("chargingCount"), other = counts.count("otherCount"), unknown = counts.count("unknownCount"))
        } catch (e: JSONException) { throw IOException("현재 상태 응답 오류", e) }
    }

    override fun recommendations(point: SearchPoint, filter: NearbyFilter): Recommendations {
        val mode = "ARRIVAL_ETA"
        return get("/recommendations", query(point, filter) + mapOf("mode" to mode, "limit" to "3")) { response ->
            if (response.optString("profile") != filter.profile || response.optString("mode") != mode)
                throw IOException("추천 조건 불일치")
            val items = response.items().sortedBy { it.getInt("rank") }.mapNotNull { item ->
                val p = item.optJSONObject("prediction")
                val c = item.getJSONObject("current")
                val time = c.optional("asOf") ?: item.optional("asOf") ?: ""
                val isFresh = fresh(time, c.optString("freshness"))
                val expires = expiry(instant(time))
                val reliable = validCounts(c, requireTotal = false)
                val state = availability(c, isFresh && reliable)
                val available = c.optInt("availableCount", 0)
                if (filter.availableOnly && (available == 0 || state == Availability.UNKNOWN)) return@mapNotNull null
                val row = StationRow(item.getString("stationId"), stationName(item.getString("name")), null,
                    item.getInt("straightDistanceM"), "지원 종류 정보 없음", available,
                    c.count("totalCount"), state, time, expires, c.count("chargingCount"), c.count("otherCount"), c.count("unknownCount"), staleObservation = !isFresh, countsReliable = reliable)
                val probability = prediction(p, row, filter, observationTimeMissing =
                    time.isEmpty() && reliable && availability(c, c.optString("freshness") == "FRESH") != Availability.UNKNOWN)
                val info = StationDetail(row.asOf, arrivalTime(p),
                    probability, null, item.optional("outputKw")?.let(::kw)?.plus(" kW"), null, null, null, null,
                    predictionExpiresAt = expiry(p?.optional("asOf")?.let(::instant)))
                Recommendation(row, info, item.optString("reason"), item.getInt("rank"),
                    item.count("etaSeconds"), item.count("roadDistanceM"))
            }.take(3)
            val basis = when (response.optString("rankingBasis")) {
                "DISTANCE_CURRENT_STATUS_OUTPUT" -> "거리·현재 상태·출력 기준"
                "CURRENT_AVAILABILITY", "CURRENT_STATUS" -> "현재 상태 기준"
                "DISTANCE_CURRENT_STATUS_OUTPUT_PREDICTION" -> "거리·현재 상태·출력·예측 기준"
                else -> "서버 추천"
            }
            val warnings = response.optJSONArray("warnings")
            val messages = (0 until (warnings?.length() ?: 0)).mapNotNull { warningText(warnings!!.getString(it)) }
                .distinct().toMutableList()
            if (filter.availableOnly && response.optJSONObject("appliedFilters")?.optBoolean("availableOnly") != true) {
                messages += "'이용 가능만'은 추천 3곳 안에서만 적용되어 표시되는 곳이 적을 수 있습니다."
            }
            Recommendations(basis, items, response.optInt("totalCandidates", -1).takeIf { it >= 0 },
                messages)
        }
    }

    /** 서버 경고 코드를 사용자 문구로 바꾼다. 모르는 코드는 화면에 노출하지 않는다. */
    private fun warningText(code: String): String? = when (code) {
        "PREDICTION_PARTIAL" -> "일부 후보는 예측 정보가 부족해 거리·현재 상태·출력으로 순위를 정했습니다."
        "PREDICTION_UNAVAILABLE" -> "예측 정보를 받지 못해 거리·현재 상태·출력으로 순위를 정했습니다."
        "ROUTE_RESULTS_INCOMPLETE" -> "일부 후보는 도로 경로를 계산하지 못해 직선거리로 안내합니다."
        else -> code.takeUnless { it.isBlank() || it.matches(Regex("[A-Z0-9_]+")) }
    }
}
