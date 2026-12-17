package com.example.data.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class WeightUnit(val wireValue: String, val label: String) {
    KG("kg", "kg"),
    G("g", "g"),
    LB("lb", "lb"),
    TON("ton", "ton"),
    QUINTAL("quintal", "quintal");

    companion object {
        fun fromWire(raw: String?): WeightUnit =
            entries.firstOrNull { it.wireValue == raw } ?: KG
    }
}

enum class PhotoSource(val wireValue: String) {
    NONE("none"),
    CAMERA("camera"),
    GALLERY("gallery");

    companion object {
        fun fromWire(raw: String?): PhotoSource =
            entries.firstOrNull { it.wireValue == raw } ?: NONE
    }
}

@Keep
@IgnoreExtraProperties
data class LedgerEntry(
    @DocumentId val id: String = "",
    val userId: String = "",
    val name: String = "",
    val entryDate: String = "",
    val weight: Double = 0.0,
    val weightUnit: String = WeightUnit.KG.wireValue,
    val rate: Double = 0.0,
    val totalAmount: Double = 0.0,
    val photoSource: String = PhotoSource.NONE.wireValue,
    val notes: String? = null,
    val localPhotoPath: String? = null,
    val photoThumbnailBase64: String? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    val resolvedUnit: WeightUnit
        get() = WeightUnit.fromWire(weightUnit)

    val resolvedPhotoSource: PhotoSource
        get() = PhotoSource.fromWire(photoSource)
}
