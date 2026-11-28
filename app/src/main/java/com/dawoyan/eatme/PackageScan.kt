package com.dawoyan.eatme

import android.graphics.Bitmap
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class PackageScan(val barcode: String?, val text: String)

suspend fun scanPackage(bitmap: Bitmap): PackageScan {
    val image = InputImage.fromBitmap(bitmap, 0)
    val options = BarcodeScannerOptions.Builder().setBarcodeFormats(
        Barcode.FORMAT_EAN_13, Barcode.FORMAT_EAN_8, Barcode.FORMAT_UPC_A, Barcode.FORMAT_UPC_E
    ).build()
    val barcode = BarcodeScanning.getClient(options).use { scanner ->
        scanner.process(image).awaitResult().firstOrNull()?.rawValue
    }
    val text = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).use { reader ->
        reader.process(image).awaitResult().text
    }
    return PackageScan(barcode, text)
}

private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        when {
            task.isCanceled -> continuation.cancel()
            task.isSuccessful -> continuation.resume(task.result)
            else -> continuation.resumeWithException(task.exception ?: IllegalStateException("Scan failed"))
        }
    }
}
