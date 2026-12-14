package com.mistermikhail.fgallery.ui

internal enum class StlDisplayMode(val label: String) {
    SHADED("С освещением"),
    COMBINED("С рёбрами"),
    WIREFRAME("Каркас"),
    FACES("Грани"),
    POINTS("Точки"),
    NORMALS("Нормали"),
    PHOTO("Фотореалистичный"),
}

internal enum class StlPhotoFloor(val label: String) {
    OFF("Без пола"),
    STUDIO("Матовый"),
    GRID("Сетка"),
}

internal data class StlPhotoSettings(
    val floor: StlPhotoFloor = StlPhotoFloor.STUDIO,
    val resolution: Int = 480,
    val seconds: Int = 8,
)

internal data class StlCamera(
    val eyeX: Double, val eyeY: Double, val eyeZ: Double,
    val targetX: Double, val targetY: Double, val targetZ: Double,
    val fov: Double, val aspect: Double, val near: Double, val far: Double,
)
