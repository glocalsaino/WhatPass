package com.glocalsaino.miwallet.passkit

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.glocalsaino.miwallet.BuildConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Sends one points movement made in "Validate pass" to the history kept in our
 * Firebase backend (see /backend/functions/points.js). Runs in WorkManager so a
 * movement made without connection is sent later; the backend only stores
 * movements of the PassSource accounts it is configured for and answers 403 to the
 * rest, which is final (no retry).
 */
class PointsMovementWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val json = inputData.getString(KEY_JSON) ?: return Result.failure()
        val body = JSONObject(json)
            .put("deviceId", PassUpdateManager.getDeviceId(applicationContext))
            .put("appVersion", BuildConfig.VERSION_NAME)
            .toString()
            .toRequestBody("application/json".toMediaType())

        return try {
            httpClient.newCall(Request.Builder().url(RECORD_URL).post(body).build()).execute().use { r ->
                when {
                    r.isSuccessful -> Result.success()
                    r.code in 400..499 -> {
                        Log.i(TAG, "Movement not recorded (${r.code}): ${r.body?.string()?.take(200)}")
                        Result.success()
                    }
                    runAttemptCount >= MAX_ATTEMPTS -> Result.failure()
                    else -> Result.retry()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Recording movement failed, will retry", e)
            if (runAttemptCount >= MAX_ATTEMPTS) Result.failure() else Result.retry()
        }
    }

    companion object {
        private const val TAG = "PointsMovementWorker"
        private const val KEY_JSON = "movement_json"
        private const val MAX_ATTEMPTS = 20
        private const val RECORD_URL =
            "https://europe-southwest1-miwallet-7b0db.cloudfunctions.net/recordPointsMovement"

        private val httpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

        fun enqueue(
            context: Context,
            host: String,
            hashedSerialNumber: String,
            templateId: String,
            editCode: String,
            field: PassSourceEditor.Field,
            before: String,
            delta: String,
            after: String,
            source: String
        ) {
            val json = JSONObject()
                .put("host", host)
                .put("hashedSerialNumber", hashedSerialNumber)
                .put("templateId", templateId)
                .put("editCode", editCode)
                .put("fieldPath", field.path)
                .put("fieldLabel", field.label)
                .put("before", before)
                .put("delta", delta)
                .put("after", after)
                .put("source", source)
                .toString()
            val request = OneTimeWorkRequestBuilder<PointsMovementWorker>()
                .setInputData(workDataOf(KEY_JSON to json))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueue(request)
        }
    }
}
