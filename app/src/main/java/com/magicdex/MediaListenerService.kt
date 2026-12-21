package com.magicdex

import android.service.notification.NotificationListenerService

/**
 * 只用来拿「通知使用权」：有了它 [android.media.session.MediaSessionManager.getActiveSessions]
 * 才能读到手机本机的媒体会话（歌名 / 进度 / 播放控制）。
 *
 * 授权不需要用户去设置里点：会话运行时 MediaPanel 会用应用自己的 ADB shell 执行
 * `cmd notification allow_listener com.magicdex/com.magicdex.MediaListenerService`。
 */
class MediaListenerService : NotificationListenerService()
