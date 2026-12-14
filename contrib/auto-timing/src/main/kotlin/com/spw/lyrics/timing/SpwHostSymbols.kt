package com.spw.lyrics.timing

/**
 * 集中维护 Salt Player for Windows (SPW 1.20.0) 宿主反射与字节码 Hook 符号。
 * 严禁将混淆类名、方法名或 Unicode 转义字面量散落到其他业务文件中。
 */
internal object SpwHostSymbols {
    // 主导航与页面叠加层
    const val MAIN_SURFACE_CLASS = "androidx.compose.ui.\u044F"
    const val NAV_CONTENT_CLASS = "androidx.compose.ui.\u07DC"
    const val NAV_CONTENT_METHOD = "\u037F"
    const val APP_NAVIGATION_CLASS = "com.xuncorp.voxzen.ui.navigation.AppNavigationKt"
    const val APP_NAVIGATION_METHOD = "AppNavigation"
    const val APP_NAVIGATION_CONTENT_ACCESSOR = "access\$Content"
    const val APP_NAVIGATION_SINGLETONS_CLASS = "com.xuncorp.voxzen.ui.navigation.ComposableSingletons\$AppNavigationKt"
    const val NAV_CONTENT_SINGLETON_CLASS = "androidx.compose.ui.\u01BC"

    // 路由与导航
    const val NAVIGATOR_CLASS = "com.xuncorp.voxzen.ui.navigation.Navigator"
    const val SCREEN_ROUTE_CLASS = "com.xuncorp.voxzen.ui.navigation.ScreenRoute"
    const val MOD_CONFIG_ROUTE_CLASS = "com.xuncorp.voxzen.ui.navigation.ScreenRoute\$ModConfigContent"

    // 侧边栏入口与单选样式互斥
    const val SIDEBAR_CLASS = "androidx.compose.ui.\u09DD"
    const val SIDEBAR_METHOD = "\u037F"
    const val SIDEBAR_VIEW_MODEL_CLASS = "androidx.compose.ui.\u07D2"
    const val SIDEBAR_ROUTE_ITEM_CLASS = "androidx.compose.ui.\u02AD\$\u052A"
    const val SIDEBAR_ROUTE_GETTER = "\u0528"
    const val SIDEBAR_ROUTE_ITEM_METHOD = "\u037F"
    const val SIDEBAR_ITEMS_CONTENT_CLASS = "androidx.compose.ui.\u09DD\$\u052F"
    const val SETTINGS_ROUTE_CLASS = "com.xuncorp.voxzen.ui.navigation.ScreenRoute\$Settings"
    const val SIDEBAR_ITEM_LAYOUT_CLASS = "androidx.compose.ui.\u060B"
    const val SIDEBAR_ITEM_STYLE_LOCAL_GETTER = "\u037F"
    const val SIDEBAR_ITEM_STYLE_CLASS = "androidx.compose.ui.\u0579"
    const val SIDEBAR_STYLE_BG_METHOD = "\u037F"
    const val SIDEBAR_STYLE_TEXT_COLOR_METHOD = "\u037F"
    const val SIDEBAR_STYLE_TEXT_STYLE_METHOD = "\u0528"
    const val SIDEBAR_STYLE_INDICATOR_METHOD = "\u052A"

    // 顶部标题栏图标回退入口
    const val CAPTION_BUTTONS_CLASS = "androidx.compose.ui.\u0285"
    const val DEBUG_CAPTION_BUTTON_CLASS = "androidx.compose.ui.\u0920"
    const val DEBUG_CAPTION_BUTTON_METHOD = "\u037F"

    // 宿主窗口材质、主画布叠加色与歌词检索顺序
    const val APP_CONFIG_CLASS = "com.xuncorp.voxzen.util.AppConfig"
    const val APP_CONFIG_LYRICS_ORDER_METHOD = "getLyricsRetrievalOrder"
    const val LYRICS_SOURCE_CLASS = "com.xuncorp.voxzen.tag.LyricsSource"
    const val MAIN_CONTENT_TINT_CLASS = "androidx.compose.ui.\u067A"
    const val MAIN_CONTENT_TINT_METHOD = "\u037F"

    // 播放曲目、播放队列与歌词热重载
    const val PISCES_MEDIA_ITEM_CLASS = "com.xuncorp.pisces.PiscesMediaItem"
    const val PISCES_ITEM_ID_METHOD = "\u037F"
    const val PISCES_ITEM_TITLE_METHOD = "\u0528"
    const val PISCES_ITEM_ARTIST_METHOD = "\u0529"
    const val PISCES_ITEM_ALBUM_METHOD = "\u052A"
    const val PISCES_ITEM_PATH_METHOD = "\u052C"
    const val PLAYBACK_CONTROLLER_CLASS = "com.xuncorp.voxzen.service.PlaybackController"
    const val PLAYBACK_CONTROLLER_ADD_TO_PLAY_METHOD = "addToPlay"
    const val PLAYBACK_MODE_CLASS = "androidx.compose.ui.\u0F4B\$\u0529"
    const val PLAYBACK_QUEUE_STATE_MODE_METHOD = "\u037F"
    const val PLAYBACK_QUEUE_STATE_NORMAL_LIST_METHOD = "\u0528"
    const val PLAYBACK_QUEUE_STATE_SHUFFLE_LIST_METHOD = "\u052A"
    const val PLAYBACK_QUEUE_ITEM_WRAPPER_GETTER = "\u0528"
    const val STATE_FLOW_CLASS = "kotlinx.coroutines.flow.StateFlow"
    const val PLAYBACK_SERVICE_GETTER = "getService\$Voxzen_composeApp"
    const val PLAYBACK_SERVICE_CLASS = "com.xuncorp.voxzen.service.PlaybackService"
    const val PLAYBACK_SERVICE_LYRICS_LOADER_ACCESSOR = "access\$getLyricsLoader\$p"
    const val PLAYBACK_LYRICS_LOADER_CLASS = "com.xuncorp.voxzen.service.PlaybackLyricsLoader"
    const val PLAYBACK_LYRICS_LOADER_RELOAD_METHOD = "reload"

    // 只读宿主 Room 数据库与原生歌单查询
    const val APP_DATABASE_HOLDER_CLASS = "com.xuncorp.voxzen.data.\u058F"
    const val APP_DATABASE_HOLDER_INSTANCE = "\u037F"
    const val APP_DATABASE_GETTER = "\u037F"
    const val ROOM_DATABASE_CLASS = "androidx.room.RoomDatabase"
    const val ROOM_DATABASE_KT_CLASS = "androidx.room.RoomDatabaseKt"
    const val POOLED_CONNECTION_CLASS = "androidx.room.PooledConnection"
    const val SQLITE_STATEMENT_CLASS = "androidx.sqlite.SQLiteStatement"
    const val COROUTINES_BUILDERS_KT_CLASS = "kotlinx.coroutines.BuildersKt"
    const val EMPTY_COROUTINE_CONTEXT_CLASS = "kotlin.coroutines.EmptyCoroutineContext"

    // 宿主内置 JAudioTagger 标签读写
    const val TAG_AUDIO_IO_CLASS = "org.jaudiotagger.audio.AudioFileIO"
    const val TAG_AUDIO_FILE_CLASS = "org.jaudiotagger.audio.AudioFile"
    const val TAG_CLASS = "org.jaudiotagger.tag.Tag"
    const val TAG_FIELD_KEY_CLASS = "org.jaudiotagger.tag.FieldKey"
    const val TAG_FIELD_CLASS = "org.jaudiotagger.tag.TagField"
    const val TAG_TEXT_FIELD_CLASS = "org.jaudiotagger.tag.TagTextField"
    const val TAG_READ_METHOD = "read"
    const val TAG_GET_METHOD = "getTag"
    const val TAG_CREATE_METHOD = "getTagOrCreateAndSetDefault"
    const val TAG_ALL_METHOD = "getAll"
    const val TAG_GET_FIELDS_METHOD = "getFields"
    const val TAG_TEXT_FIELD_CONTENT_METHOD = "getContent"
    const val TAG_SET_METHOD = "setField"
    const val TAG_DELETE_METHOD = "deleteField"
    const val TAG_COMMIT_METHOD = "commit"
    const val TAG_ARTWORK_CLASS = "org.jaudiotagger.tag.images.Artwork"
    const val TAG_ARTWORK_LIST_METHOD = "getArtworkList"
    const val TAG_ARTWORK_DATA_METHOD = "getBinaryData"
    const val TAG_FIELD_LYRICS = "LYRICS"
    const val TAG_FIELD_TITLE = "TITLE"
    const val TAG_FIELD_ARTIST = "ARTIST"
    const val TAG_FIELD_ALBUM = "ALBUM"
}
