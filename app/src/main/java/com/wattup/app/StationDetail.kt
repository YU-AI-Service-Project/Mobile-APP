package com.wattup.app

import kotlin.math.roundToInt

data class StationDetail(val asOf: String, val targetAt: String?, val probability: Double?,
                         val connector: String?, val output: String?, val address: String?,
                         val chargingRate: String?, val parkingFee: String?, val hours: String?,
                         val current: StationRow? = null, val restrictions: String? = null,
                         val operator: String? = null, val phone: String? = null,
                         val chargers: List<ChargerObservation> = emptyList(), val speedText: String? = null,
                         val predictionExpiresAt: Long? = null, val sample: Boolean = false) {
    val percent = probability?.takeIf { it in 0.0..1.0 }?.let { (it * 100).roundToInt() }
    val targetLabel: String? by lazy { targetAt?.let(::koreanTime) }
    /** 도착 예정 시각(한국시간 HH:mm). 예측은 1시간 이내라 날짜는 생략한다. */
    val targetClock: String? by lazy { targetAt?.let(::koreanClock) }
    val forecastLabel get() = if (sample) "샘플 예측 · $forecastText" else
        "도착 시 가용 확률 $forecastText" + (targetClock?.let { "\n도착 예정 $it" } ?: "")
    /** 상세 화면의 좁은 칸용: 제목·값·시각을 줄로 나눠 단어가 중간에 잘리지 않게 한다. */
    val compactForecastLabel get() = if (sample) "샘플 예측\n$forecastText" else
        "도착 시 가용 확률\n$forecastText" + (targetClock?.let { "\n도착 예정 $it" } ?: "")
    val forecastText get() = when {
        percent == null -> "예측 정보 부족"
        probability!! > 0 && percent == 0 -> "1% 미만"
        probability < 1 && percent == 100 -> "99% 초과"
        else -> "$percent%"
    }
}

data class ChargerObservation(val specification: String, val state: String, val observed: String?,
                              val expiresAt: Long? = null) {
    private val observedLabel by lazy { observed?.let(::koreanTime) }
    fun label(now: Long, stationStale: Boolean): String {
        val status = if (stationStale || (expiresAt != null && now >= expiresAt)) "정보 확인 필요" else state
        return "$specification · $status" + (observedLabel?.let { " (관측 ${keepTogether(it)})" } ?: "")
    }
}
