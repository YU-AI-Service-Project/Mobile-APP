package com.wattup.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import kotlin.math.ceil

internal fun stationBadge(station: StationRow, density: Float): Bitmap {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12 * density }
    val padding = 5 * density
    val width = ceil(paint.measureText(station.badge) + 2 * padding).toInt()
    val height = ceil(paint.descent() - paint.ascent() + 2 * padding).toInt()
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    paint.color = station.status.color
    canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), padding, padding, paint)
    paint.color = Color.WHITE
    canvas.drawText(station.badge, padding, padding - paint.ascent(), paint)
    return bitmap
}

/**
 * 지도용 작은 핀: 상태 색 원 안에 가용 대수만 적는다. 긴 글자 라벨이 서로 겹쳐 지도를 가리던 문제를 줄인다.
 * 자세한 상태는 핀을 눌러 여는 상세 화면과 아래 목록에서 본다.
 */
internal fun stationPin(station: StationRow, density: Float): Bitmap {
    val size = ceil(26 * density).toInt()
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val radius = size / 2f
    paint.color = Color.WHITE
    canvas.drawCircle(radius, radius, radius, paint)
    paint.color = station.status.color
    canvas.drawCircle(radius, radius, radius - 2 * density, paint)
    paint.color = Color.WHITE
    paint.textSize = 13 * density
    paint.isFakeBoldText = true
    paint.textAlign = Paint.Align.CENTER
    val text = station.pinText
    canvas.drawText(text, radius, radius - (paint.descent() + paint.ascent()) / 2, paint)
    return bitmap
}
