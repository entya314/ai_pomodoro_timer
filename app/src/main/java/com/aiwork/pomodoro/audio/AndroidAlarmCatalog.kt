package com.aiwork.pomodoro.audio

import android.content.ContentUris
import android.content.Context
import android.media.RingtoneManager
import android.net.Uri
import android.provider.MediaStore

data class AndroidAlarmSound(val title: String, val uri: String)

object AndroidAlarmCatalog {
    fun list(context: Context): List<AndroidAlarmSound> {
        val defaultAlarm = runCatching {
            RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM)
        }.getOrNull()?.let {
            AndroidAlarmSound(
                "端末の既定アラーム音",
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM).toString(),
            )
        }
        val alarms = runCatching { listRingtones(context) }
            .getOrElse { listInternalAlarms(context) }
        return (listOfNotNull(defaultAlarm) + alarms).distinctBy(AndroidAlarmSound::uri)
    }

    private fun listRingtones(context: Context): List<AndroidAlarmSound> {
        val manager = RingtoneManager(context).apply { setType(RingtoneManager.TYPE_ALARM) }
        return manager.cursor?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val title = cursor.getString(RingtoneManager.TITLE_COLUMN_INDEX)
                    val media = cursor.getString(RingtoneManager.URI_COLUMN_INDEX)
                    if (title.isNullOrBlank() || media.isNullOrBlank()) continue
                    val uri = ContentUris.withAppendedId(
                        Uri.parse(media),
                        cursor.getLong(RingtoneManager.ID_COLUMN_INDEX),
                    )
                    add(AndroidAlarmSound(title, uri.toString()))
                }
            }
        }.orEmpty()
    }

    private fun listInternalAlarms(context: Context): List<AndroidAlarmSound> = runCatching {
        val media = MediaStore.Audio.Media.INTERNAL_CONTENT_URI
        context.contentResolver.query(
            media,
            arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE),
            "${MediaStore.Audio.Media.IS_ALARM} = 1",
            null,
            MediaStore.Audio.Media.DEFAULT_SORT_ORDER,
        )?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val title = cursor.getString(1)
                    if (!title.isNullOrBlank()) {
                        add(AndroidAlarmSound(title, ContentUris.withAppendedId(media, cursor.getLong(0)).toString()))
                    }
                }
            }
        }.orEmpty()
    }.getOrDefault(emptyList())
}
