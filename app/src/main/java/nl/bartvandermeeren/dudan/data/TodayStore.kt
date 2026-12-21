package nl.bartvandermeeren.dudan.data

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Instances
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

private val Context.todayStore by preferencesDataStore(name = "today")

internal class TodayStore(private val context: Context, private val account: String) {
    private val key = stringPreferencesKey(account)
    private fun decode(blob: String?) = if (blob == null) TodayList()
        else Json.decodeFromString<TodayList>(checkNotNull(SecretBox.decrypt(blob)))

    suspend fun read() = withContext(Dispatchers.IO) { decode(context.todayStore.data.first()[key]) }

    suspend fun change(update: (TodayList) -> TodayList): TodayList = withContext(Dispatchers.IO) {
        val prefs = context.todayStore.edit {
            check(PushWakes.accountOf(SettingsRepository(context).current().server) == account)
            val previous = decode(it[key])
            val next = update(previous)
            if (previous != next) it[key] = SecretBox.encrypt(Json.encodeToString(next))
        }
        TodayWidget.refreshLocal(context)
        decode(prefs[key])
    }
}

internal fun Context.canReadCalendar() =
    checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

/** Instances expands recurring events. Only visible, upcoming timed events enter the widget. */
internal fun Context.nextAppointments(now: Long, limit: Int): List<Appointment> {
    val uri = Instances.CONTENT_URI.buildUpon()
    ContentUris.appendId(uri, now)
    ContentUris.appendId(uri, now + 7 * 86_400_000L)
    val filter = "${Instances.VISIBLE}=1 AND ${Instances.ALL_DAY}=0 AND ${Instances.BEGIN}>? " +
        "AND (${Instances.STATUS} IS NULL OR ${Instances.STATUS}!=${Instances.STATUS_CANCELED}) " +
        "AND (${Instances.SELF_ATTENDEE_STATUS} IS NULL OR ${Instances.SELF_ATTENDEE_STATUS}!=${Attendees.ATTENDEE_STATUS_DECLINED})"
    return checkNotNull(contentResolver.query(uri.build(), arrayOf(Instances.TITLE, Instances.BEGIN, Instances.END, Instances.EVENT_ID),
        filter, arrayOf(now.toString()), "${Instances.BEGIN} ASC, ${Instances.EVENT_ID} ASC")).use { cursor ->
        buildList {
            while (size < limit && cursor.moveToNext()) {
                add(Appointment(cursor.getString(0).orEmpty().widgetText(), cursor.getLong(1), cursor.getLong(2), cursor.getLong(3)))
            }
        }
    }
}
