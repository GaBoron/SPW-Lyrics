package com.spw.lyrics.timing

import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.coroutines.Continuation

internal data class HostPlaylistOption(
    val id: String,
    val title: String,
    val trackCount: Int
)

/**
 * 只读桥接 SPW 1.20.0 原生歌单（Room Database）与当前活跃播放队列。
 * 严格遵循纯 JVM 隔离（无 Compose/Swing），所有混淆符号来自 SpwHostSymbols。
 */
internal object SpwHostScopeBridge {
    private val readGetters = object : ClassValue<Map<Class<*>, List<Method>>>() {
        override fun computeValue(type: Class<*>): Map<Class<*>, List<Method>> = type.methods
            .filter {
                it.parameterCount == 0 && it.declaringClass != Any::class.java &&
                    !Modifier.isStatic(it.modifiers) && !it.isBridge && !it.isSynthetic
            }
            .groupBy { it.returnType }
    }

    private fun readGetter(owner: Class<*>, mappedName: String, returnType: Class<*>): Method {
        val candidates = readGetters.get(owner)[returnType].orEmpty()
        return candidates.singleOrNull { it.name == mappedName }
            ?: candidates.singleOrNull()
            ?: throw NoSuchMethodException("${owner.name}: 只读 getter 不匹配（$mappedName）")
    }

    fun listNativePlaylists(): List<HostPlaylistOption> = runCatching {
        val appDb = resolveAppDatabase()
        val list = ArrayList<HostPlaylistOption>()
        val sql = """
            SELECT P.id, P.title,
                   (SELECT COUNT(*) FROM PlaylistTrack PT WHERE PT.playlistId = P.id AND PT.isRemoved = 0) AS trackCount
            FROM Playlist P
            ORDER BY P.`order` ASC, P.createdTime DESC
        """.trimIndent()
        runReaderPreparedQuery(appDb, sql) { stmt, api ->
            while (api.step(stmt)) {
                list += HostPlaylistOption(
                    id = api.getText(stmt, 0),
                    title = api.getText(stmt, 1).ifBlank { "(未命名歌单)" },
                    trackCount = api.getInt(stmt, 2)
                )
            }
        }
        list
    }.getOrElse { err ->
        TimingLog.warnOnce("list-playlists", "读取 SPW 原生歌单列表失败", err)
        emptyList()
    }

    fun readNativePlaylistTrackKeys(playlistId: String): Set<String> {
        val id = playlistId.trim()
        if (id.isEmpty()) return emptySet()
        return runCatching {
            val appDb = resolveAppDatabase()
            val keys = LinkedHashSet<String>()
            val sql = """
                SELECT T.path
                FROM PlaylistTrack PT
                JOIN SyncTrack S ON S.scopeId = PT.scopeId AND S.id = PT.syncTrackId
                JOIN Track T ON T.id = S.playbackTrackId
                WHERE PT.playlistId = ? AND PT.isRemoved = 0
                ORDER BY PT.`order` ASC, PT.addedTime ASC
            """.trimIndent()
            runReaderPreparedQuery(appDb, sql, listOf(id)) { stmt, api ->
                while (api.step(stmt)) {
                    val norm = PathRules.normalizePathKey(api.getText(stmt, 0))
                    if (norm.isNotEmpty()) keys += norm
                }
            }
            keys
        }.getOrElse { err ->
            TimingLog.warnOnce("playlist-tracks:$id", "读取歌单曲目失败", err)
            emptySet()
        }
    }

    fun readCurrentQueueTrackKeys(): List<String> = runCatching {
        val controllerCls = Class.forName(SpwHostSymbols.PLAYBACK_CONTROLLER_CLASS)
        val instance = controllerCls.getField("INSTANCE").get(null) ?: return emptyList()
        val modeCls = Class.forName(SpwHostSymbols.PLAYBACK_MODE_CLASS)
        val stateFlowCls = Class.forName(SpwHostSymbols.STATE_FLOW_CLASS)
        val stateFlow = controllerCls.getMethod("getPlaybackQueueState").invoke(instance) ?: return emptyList()
        val queueState = stateFlowCls.getMethod("getValue").invoke(stateFlow) ?: return emptyList()

        val modeGetter = readGetter(queueState.javaClass, SpwHostSymbols.PLAYBACK_QUEUE_STATE_MODE_METHOD, modeCls)
        modeGetter.isAccessible = true
        val modeName = (modeGetter.invoke(queueState) as? Enum<*>)?.name ?: "Circle"
        val listMethodName = if (modeName == "Random") {
            SpwHostSymbols.PLAYBACK_QUEUE_STATE_SHUFFLE_LIST_METHOD
        } else {
            SpwHostSymbols.PLAYBACK_QUEUE_STATE_NORMAL_LIST_METHOD
        }
        val rawList = queueState.javaClass.getMethod(listMethodName).invoke(queueState) as? List<*> ?: return emptyList()
        val piscesCls = Class.forName(SpwHostSymbols.PISCES_MEDIA_ITEM_CLASS)
        val pathGetter = piscesCls.getMethod(SpwHostSymbols.PISCES_ITEM_PATH_METHOD)

        val keys = ArrayList<String>(rawList.size)
        for (entry in rawList) {
            if (entry == null) continue
            val mediaObj = if (piscesCls.isInstance(entry)) {
                entry
            } else {
                val getter = readGetter(entry.javaClass, SpwHostSymbols.PLAYBACK_QUEUE_ITEM_WRAPPER_GETTER, Any::class.java)
                getter.invoke(entry)
            } ?: continue
            if (!piscesCls.isInstance(mediaObj)) continue
            val rawPath = pathGetter.invoke(mediaObj) as? String ?: ""
            val norm = PathRules.normalizePathKey(rawPath)
            if (norm.isNotEmpty()) keys += norm
        }
        keys.distinct()
    }.getOrElse { err ->
        TimingLog.warnOnce("read-queue", "读取 SPW 当前播放队列失败", err)
        emptyList()
    }

    private fun resolveAppDatabase(): Any {
        val holderCls = Class.forName(SpwHostSymbols.APP_DATABASE_HOLDER_CLASS)
        val holderInstance = holderCls.getField(SpwHostSymbols.APP_DATABASE_HOLDER_INSTANCE).get(null)
            ?: error("无法获取 AppDatabase 持有者实例")
        return holderCls.getMethod(SpwHostSymbols.APP_DATABASE_GETTER).invoke(holderInstance)
            ?: error("无法获取 SPW AppDatabase 实例")
    }

    private class StatementApi(stmtCls: Class<*>) {
        private val bindTextMethod = stmtCls.getMethod("bindText", Int::class.javaPrimitiveType, String::class.java)
        private val stepMethod = stmtCls.getMethod("step")
        private val isNullMethod = stmtCls.getMethod("isNull", Int::class.javaPrimitiveType)
        private val getTextMethod = stmtCls.getMethod("getText", Int::class.javaPrimitiveType)
        private val getIntMethod = stmtCls.getMethod("getInt", Int::class.javaPrimitiveType)

        fun bindText(stmt: Any, index: Int, value: String) {
            bindTextMethod.invoke(stmt, index, value)
        }
        fun step(stmt: Any): Boolean = stepMethod.invoke(stmt) as? Boolean ?: false
        fun isNull(stmt: Any, index: Int): Boolean = isNullMethod.invoke(stmt, index) as? Boolean ?: true
        fun getText(stmt: Any, index: Int): String = if (isNull(stmt, index)) "" else (getTextMethod.invoke(stmt, index) as? String ?: "")
        fun getInt(stmt: Any, index: Int): Int = if (isNull(stmt, index)) 0 else (getIntMethod.invoke(stmt, index) as? Int ?: 0)
    }

    private fun runReaderPreparedQuery(
        appDb: Any,
        sql: String,
        bindParams: List<String> = emptyList(),
        consumer: (stmt: Any, api: StatementApi) -> Unit
    ) {
        val roomDbCls = Class.forName(SpwHostSymbols.ROOM_DATABASE_CLASS)
        val roomDbKtCls = Class.forName(SpwHostSymbols.ROOM_DATABASE_KT_CLASS)
        val pooledConnCls = Class.forName(SpwHostSymbols.POOLED_CONNECTION_CLASS)
        val stmtCls = Class.forName(SpwHostSymbols.SQLITE_STATEMENT_CLASS)

        val useReader = roomDbKtCls.getMethod(
            "useReaderConnection",
            roomDbCls,
            Function2::class.java,
            Continuation::class.java
        )
        val usePrepared = pooledConnCls.getMethod(
            "usePrepared",
            String::class.java,
            Function1::class.java,
            Continuation::class.java
        )
        val stmtApi = StatementApi(stmtCls)

        val stmtHandler: (Any?) -> Any? = { stmt ->
            if (stmt != null) {
                bindParams.forEachIndexed { idx, value ->
                    stmtApi.bindText(stmt, idx + 1, value)
                }
                consumer(stmt, stmtApi)
            }
            Unit
        }
        val readerBlock: (Any?, Any?) -> Any? = { transactor, cont ->
            usePrepared.invoke(transactor, sql, stmtHandler, cont)
        }

        val buildersCls = Class.forName(SpwHostSymbols.COROUTINES_BUILDERS_KT_CLASS)
        val emptyCtx = Class.forName(SpwHostSymbols.EMPTY_COROUTINE_CONTEXT_CLASS).getField("INSTANCE").get(null)
        val coroutineContextCls = Class.forName("kotlin.coroutines.CoroutineContext")
        val runBlockingMethod = buildersCls.getMethod("runBlocking", coroutineContextCls, Function2::class.java)
        val block: (Any?, Any?) -> Any? = { _, cont ->
            @Suppress("UNCHECKED_CAST")
            useReader.invoke(null, appDb, readerBlock, cont as Continuation<Any?>)
        }
        runBlockingMethod.invoke(null, emptyCtx, block)
    }
}
