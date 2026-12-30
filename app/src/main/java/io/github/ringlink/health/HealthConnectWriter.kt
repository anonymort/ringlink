package io.github.ringlink.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Percentage
import androidx.health.connect.client.units.Temperature
import androidx.health.connect.client.units.TemperatureDelta
import java.util.concurrent.ConcurrentHashMap
import io.github.ringlink.data.Settings
import io.github.ringlink.data.RingNames
import java.time.Instant
import java.time.ZoneId

/**
 * Exports locally stored ring data into Health Connect — the on-device health store that replaced
 * Google Fit (whose APIs are deprecated and supported only to the end of 2026).
 *
 * Everything is written with a deterministic `clientRecordId` derived from the ring's own counter,
 * so re-syncing an overlapping range upserts instead of duplicating. Health Connect stamps the
 * writing app as the data origin, and the user can inspect or delete any of it.
 */
class HealthConnectWriter(private val context: Context) {

    private val names = RingNames(context, Settings(context))
    private val devices = ConcurrentHashMap<String, Device>()

    /**
     * The device a record came from, per ring.
     *
     * Every record used to be stamped with one fixed "RingConn Gen 3", so readings from the Gen 2
     * were labelled as a Gen 3 and nothing in Health Connect could tell the two rings apart. Each
     * ring now appears as itself — "Gen 3 · F749", "Gen 2 · CEF0" — so the source of every reading
     * can be seen there too.
     */
    private fun deviceFor(ringId: String): Device = devices.getOrPut(ringId) {
        val ring = names.ring(ringId)
        Device(
            manufacturer = "RingConn",
            model = listOfNotNull(ring.generation?.let { "Gen $it" }, ring.shortName).joinToString(" · "),
            type = Device.TYPE_RING,
        )
    }


    internal fun permission(metric: Metric) = HealthPermission.getWritePermission(
        when (metric) {
            Metric.HEART -> HeartRateRecord::class
            Metric.HRV -> HeartRateVariabilityRmssdRecord::class
            Metric.OXYGEN -> OxygenSaturationRecord::class
            Metric.BREATHS -> RespiratoryRateRecord::class
            Metric.TEMPERATURE -> SkinTemperatureRecord::class
            Metric.STEPS -> StepsRecord::class
            Metric.SLEEP -> SleepSessionRecord::class
        },
    )

    fun skinTemperatureSupported(): Boolean = runCatching {
        client().features.getFeatureStatus(HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE) ==
            HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
    }.getOrDefault(false)

    fun isAvailable(): Boolean =
        HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE

    private fun client() = HealthConnectClient.getOrCreate(context)

    suspend fun grantedPermissions(): Set<String> =
        client().permissionController.getGrantedPermissions()

    /** No broad time-range deletion. These IDs must come from a verified local write receipt. */
    internal suspend fun retireSleep(ids: List<String>) {
        if (ids.isNotEmpty()) client().deleteRecords(SleepSessionRecord::class, emptyList(), ids)
    }

    internal suspend fun insert(batch: List<Pair<Output, Receipt>>) {
        val records = batch.map { (output, receipt) -> record(output, receipt.version) }
        // insertRecords is atomic for one batch. A crash after the write is safe to replay by ID.
        client().insertRecords(records)
    }

    private fun record(o: Output, version: Long): Record {
        val start = Instant.ofEpochMilli(o.start)
        val end = Instant.ofEpochMilli(o.end)
        val zone = ZoneId.systemDefault().rules
        val offset = zone.getOffset(start)
        val meta = Metadata.autoRecorded(
            device = deviceFor(o.ring),
            clientRecordId = o.id,
            clientRecordVersion = version,
        )
        return when (o.kind) {
            Metric.HEART -> HeartRateRecord(
                startTime = start, startZoneOffset = offset, endTime = end, endZoneOffset = zone.getOffset(end),
                samples = listOf(HeartRateRecord.Sample(time = start, beatsPerMinute = requireNotNull(o.value).toLong())),
                metadata = meta,
            )
            Metric.HRV -> HeartRateVariabilityRmssdRecord(
                time = start, zoneOffset = offset, heartRateVariabilityMillis = requireNotNull(o.value), metadata = meta,
            )
            Metric.OXYGEN -> OxygenSaturationRecord(
                time = start, zoneOffset = offset, percentage = Percentage(requireNotNull(o.value)), metadata = meta,
            )
            Metric.BREATHS -> RespiratoryRateRecord(
                time = start, zoneOffset = offset, rate = requireNotNull(o.value), metadata = meta,
            )
            Metric.STEPS -> StepsRecord(
                startTime = start, startZoneOffset = offset, endTime = end, endZoneOffset = zone.getOffset(end),
                count = requireNotNull(o.value).toLong(), metadata = meta,
            )
            Metric.SLEEP -> SleepSessionRecord(
                startTime = start, startZoneOffset = offset, endTime = end, endZoneOffset = zone.getOffset(end),
                title = "Estimated from movement and heart rate", metadata = meta,
            )
            Metric.TEMPERATURE -> SkinTemperatureRecord(
                startTime = start, startZoneOffset = offset, endTime = end, endZoneOffset = zone.getOffset(end),
                metadata = meta,
                deltas = o.deltas.map { (at, delta) ->
                    SkinTemperatureRecord.Delta(Instant.ofEpochMilli(at), TemperatureDelta.celsius(delta))
                },
                baseline = Temperature.celsius(requireNotNull(o.value)),
                measurementLocation = SkinTemperatureRecord.MEASUREMENT_LOCATION_FINGER,
            )
        }
    }
}
