package com.turemanz.musicplayer

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews

class MusicWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (appWidgetId in appWidgetIds) {
            updateSingleWidget(context, appWidgetManager, appWidgetId)
        }
    }

    companion object {
        private fun serviceActionPi(context: Context, reqCode: Int, actionName: String): PendingIntent {
            val intent = Intent(context, MusicPlaybackService::class.java).setAction(actionName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(context, reqCode, intent, flags)
            } else {
                PendingIntent.getService(context, reqCode, intent, flags)
            }
        }

        fun updateAllWidgets(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, MusicWidgetProvider::class.java))
            for (id in ids) {
                updateSingleWidget(context, mgr, id)
            }
        }

        private fun updateSingleWidget(context: Context, mgr: AppWidgetManager, widgetId: Int) {
            val prefs = context.getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE)
            val title = prefs.getString("widget_title", "")?.ifBlank { "OnSound Music" } ?: "OnSound Music"
            val isPlaying = prefs.getBoolean("widget_playing", false)
            val idx = prefs.getInt("last_track_idx", -1)
            val count = prefs.getInt("widget_track_count", 0)
            val subtitle = when {
                isPlaying && count > 0 && idx >= 0 -> "${idx + 1} / $count · 재생 중"
                isPlaying -> "재생 중"
                count > 0 && idx >= 0 -> "${idx + 1} / $count · 일시정지"
                count > 0 -> "총 ${count}곡 · 탭하여 재생"
                else -> "탭하여 앱 열기"
            }

            val views = RemoteViews(context.packageName, R.layout.widget_music_player)
            views.setTextViewText(R.id.widgetMusicTitle, title)
            views.setTextViewText(R.id.widgetMusicSubtitle, subtitle)
            views.setImageViewResource(
                R.id.widgetBtnPlayPause,
                if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
            )

            val openPi = PendingIntent.getActivity(
                context, 10, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widgetMusicIcon, openPi)
            views.setOnClickPendingIntent(R.id.widgetMusicInfoArea, openPi)

            views.setOnClickPendingIntent(R.id.widgetBtnPrev, serviceActionPi(context, 11, MusicPlaybackService.ACTION_PREV))
            views.setOnClickPendingIntent(R.id.widgetBtnPlayPause, serviceActionPi(context, 12, MusicPlaybackService.ACTION_PLAY_PAUSE))
            views.setOnClickPendingIntent(R.id.widgetBtnNext, serviceActionPi(context, 13, MusicPlaybackService.ACTION_NEXT))

            mgr.updateAppWidget(widgetId, views)
        }
    }
}
