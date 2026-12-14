package com.wattup.app

internal interface StationSource {
    val description: String
    fun places(query: String): List<Place>
    fun supportedSpeeds(stationId: String): String? = null
    fun nearby(point: SearchPoint, filter: NearbyFilter): NearbyResult
    fun detail(row: StationRow, filter: NearbyFilter, origin: SearchPoint? = null, onCurrent: (StationDetail) -> Unit = {}): StationDetail
    fun favoriteDetail(bookmark: Bookmark, origin: SearchPoint? = null, onCurrent: (StationDetail) -> Unit = {}): StationDetail = detail(bookmark.pendingRow(), NearbyFilter(), origin, onCurrent)
    fun recommendations(point: SearchPoint, filter: NearbyFilter): Recommendations
    /** 한 충전소의 도착 시 가용 확률. 예측이 없으면 null. */
    fun arrival(row: StationRow, filter: NearbyFilter, origin: SearchPoint): Arrival? = null
}

data class Arrival(val probability: Double, val targetAt: String?, val etaSeconds: Int?)
