package com.wattup.app

enum class Speed(val title: String) { ALL("전체"), FAST("급속"), SLOW("완속") }

data class NearbyFilter(val speed: Speed = Speed.ALL, val availableOnly: Boolean = false, val dcCombo: Boolean = false, val radiusM: Int = 3000) {
    val radiusText get() = if (radiusM % 1000 == 0) "${radiusM / 1000}km" else "${radiusM}m"
    val profile get() = when {
        dcCombo -> "DC_COMBO"
        speed == Speed.SLOW -> "AC_SLOW"
        else -> "ALL"
    }
    val title get() = listOfNotNull(
        when (speed) {
            Speed.FAST -> "급속 50kW 이상"
            Speed.SLOW -> "완속"
            Speed.ALL -> if (dcCombo) null else "전체"
        },
        "DC콤보".takeIf { dcCombo },
        "이용 가능만".takeIf { availableOnly }
    ).joinToString(" · ")
}

enum class Availability(val title: String, val color: Int) {
    FREE("여유", 0xff126b48.toInt()), BUSY("혼잡", 0xff996000.toInt()),
    UNAVAILABLE("점검·고장", 0xff715d54.toInt()), FULL("만차", 0xffa63232.toInt()), UNKNOWN("정보 확인 필요", 0xff505a61.toInt())
}

/** 공공데이터 원본 이름의 밑줄(예: "대구시_대구시청 지상1층")을 사람이 읽는 띄어쓰기로 바꾼다. */
internal fun stationName(raw: String): String = raw.replace('_', ' ').replace(Regex("\\s+"), " ").trim().ifEmpty { raw }

/** 좁은 칸에서 "1/1" 과 "대" 처럼 한 덩어리가 줄바꿈으로 갈라지지 않게 공백을 붙는 공백으로 바꾼다. */
internal fun keepTogether(text: String): String = text.replace(' ', '\u00A0')

data class StationRow(val id: String, val name: String, val point: SearchPoint?,
                      val meters: Int, val speedText: String, val available: Int,
                      val total: Int?, val status: Availability, val asOf: String = "", val expiresAt: Long? = null,
                      val charging: Int? = null, val other: Int? = null, val unknown: Int? = null,
                      val staleObservation: Boolean = status == Availability.UNKNOWN,
                      val needsSpeedLookup: Boolean = false, val countsReliable: Boolean = true) {
    val observedLabel by lazy { asOf.takeIf { it.isNotBlank() }?.let(::koreanTime) }
    val badge: String get() = if (status == Availability.UNKNOWN) status.title
        else "${status.title} · 가용 $available${total?.let { "/$it" }.orEmpty()}대"
    /** 지도 핀에 쓰는 짧은 표기: 가용 대수만 (확인 불가는 "?") */
    val pinText: String get() = if (status == Availability.UNKNOWN) "?" else available.toString()

    fun at(now: Long): StationRow = if (expiresAt != null && now >= expiresAt && !staleObservation)
        copy(status = Availability.UNKNOWN, staleObservation = true) else this
}


data class NearbyResult(val rows: List<StationRow>, val total: Int?) {
    fun summary(displayed: Int): String = when {
        total != null && total > displayed -> "전체 ${total}곳 중 ${displayed}곳 표시"
        displayed == 0 -> "조건에 맞는 충전소 없음 · 반경이나 필터를 변경해 주세요."
        else -> "충전소 ${displayed}곳 표시"
    }
}

/**
 * 현재 상태 분류. 가용 대수만이 아니라 전체 대수 대비 비율을 함께 본다.
 * - 1/1, 1/2 처럼 비어 있는 비율이 높으면 '여유'
 * - 3대 이상 중 1대만 남았거나 남은 비율이 25% 이하이면 '혼잡'
 * - 빈 충전기가 없고 충전 중인 것이 있으면 '만차', 충전 중도 없으면(모두 고장·점검) '점검·고장'
 */
internal fun availabilityOf(available: Int, total: Int, charging: Int, unknown: Int, isFresh: Boolean): Availability = when {
    !isFresh -> Availability.UNKNOWN
    available == 0 && unknown > 0 -> Availability.UNKNOWN
    available == 0 && charging > 0 -> Availability.FULL
    available == 0 -> Availability.UNAVAILABLE
    total > 0 && ((available == 1 && total >= 3) || available * 4 <= total) -> Availability.BUSY
    else -> Availability.FREE
}

/** 환경부 충전기 타입 코드·서버 커넥터 코드를 사용자 명칭으로 바꾼다. */
internal fun connectorLabel(typeCode: String?, connector: String?): String = when (typeCode) {
    "01" -> "DC차데모"
    "02" -> "AC완속"
    "03" -> "DC차데모·AC3상"
    "04" -> "DC콤보"
    "05" -> "DC차데모·DC콤보"
    "06" -> "DC차데모·AC3상·DC콤보"
    "07" -> "AC3상"
    "08" -> "DC콤보(완속)"
    "09" -> "NACS"
    "10" -> "DC콤보·NACS"
    else -> when (connector) {
        null, "" -> "커넥터 정보 없음"
        "DC_COMBO" -> "DC콤보"
        "AC_SLOW" -> "AC완속"
        "DC_CHADEMO" -> "DC차데모"
        "AC3" -> "AC3상"
        else -> connector.replace('_', ' ')
    }
}

/** "200.0" → "200", "7.7" → "7.7" */
internal fun kw(value: String): String = value.toDoubleOrNull()?.let {
    if (it % 1.0 == 0.0) it.toLong().toString() else it.toString()
} ?: value
