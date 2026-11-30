package com.example.data

import android.content.Context
import android.net.Uri
import com.example.data.local.ActivityNotificationEntity
import com.example.data.local.AppliedSocialActionEntity
import com.example.data.local.BlockedUserEntity
import com.example.data.local.ChatDatabase
import com.example.data.local.MessageEntity
import com.example.data.local.ProfileExtraEntity
import com.example.data.local.SocialCommentEntity
import com.example.data.local.SocialPostEntity
import com.example.data.local.SocialRelationEntity
import com.example.data.local.ThreadReadEntity
import com.example.data.local.UserEntity
import com.example.data.model.ActivityNotification
import com.example.data.model.ActivityType
import com.example.data.model.BLOCKED_MESSAGE
import com.example.data.model.BROADCAST_TARGET_ID
import com.example.data.model.BlockedUser
import com.example.data.model.ChatMessage
import com.example.data.model.ChatUser
import com.example.data.model.FeedPayload
import com.example.data.model.LocationPayload
import com.example.data.model.MediaPayload
import com.example.data.model.MessageDeliveryStatus
import com.example.data.model.MessageKind
import com.example.data.model.NetworkResult
import com.example.data.model.SignalingEnvelope
import com.example.data.model.SocialActionEnvelope
import com.example.data.model.SocialComment
import com.example.data.model.SocialMediaType
import com.example.data.model.SocialPost
import com.example.data.model.SocialRelation
import com.example.data.model.UploadProgressState
import com.example.data.model.UserProfileExtras
import com.example.data.model.UserSession
import com.example.data.network.ApiService
import com.example.data.network.BackendConfig
import com.example.data.network.BackendJsonParser
import com.example.data.network.MediaUploadService
import com.example.data.network.RetrofitClient
import com.example.data.network.SupabaseRestClient
import com.example.location.LocationTracker
import com.example.media.MediaHelper
import com.example.notifications.ChatNotificationHelper
import com.example.webrtc.CallUiState
import com.example.webrtc.SignalingClient
import com.example.webrtc.SignalingTransportState
import com.example.webrtc.WebRTCClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class ChatRepository(
    context: Context,
    private val api: ApiService = RetrofitClient.apiService,
    private val sessionManager: SessionManager = SessionManager(context.applicationContext),
    private val database: ChatDatabase = ChatDatabase.getInstance(context.applicationContext),
    private val notificationHelper: ChatNotificationHelper = ChatNotificationHelper(context.applicationContext),
    private val mediaUploadService: MediaUploadService = MediaUploadService(context.applicationContext, api),
    private val supabaseClient: SupabaseRestClient = SupabaseRestClient()
) {
    private val appContext = context.applicationContext
    private val dao = database.chatDao()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    val signalingClient = SignalingClient(RetrofitClient.okHttpClient, api)
    val webRTCClient = WebRTCClient(appContext, signalingClient)
    val locationTracker = LocationTracker(appContext)

    private var pollingJob: Job? = null
    private var liveLocationJob: Job? = null
    private var baselineLoaded = false
    @Volatile
    private var activePeerTarget: String? = null
    private val seenMessageKeys = Collections.synchronizedSet(mutableSetOf<String>())
    private val processedSocialActionIds = Collections.synchronizedSet(mutableSetOf<String>())
    private val pendingFollowMutations = ConcurrentHashMap<String, Pair<Boolean, Long>>()

    private fun normalizeId(raw: String): String = raw.trim().removePrefix("@")

    private val _session = MutableStateFlow<UserSession?>(null)
    val session: StateFlow<UserSession?> = _session.asStateFlow()

    val users: Flow<List<ChatUser>> = dao.observeUsers().map { entities ->
        entities.map { it.toDomain() }
    }

    val messages: Flow<List<ChatMessage>> = dao.observeAllMessages().map { entities ->
        entities.map { it.toDomain() }
    }

    val threadReads: Flow<Map<String, Long>> = dao.observeThreadReads().map { list ->
        list.associate { it.threadId to it.lastReadMs }
    }

    val socialPosts: Flow<List<SocialPost>> = dao.observeSocialPosts().map { entities ->
        entities.map { it.toDomain() }
    }

    val socialComments: Flow<Map<String, List<SocialComment>>> = dao.observeAllComments().map { list ->
        list.map { it.toDomain() }.groupBy { it.postId }
    }

    val profileExtras: Flow<Map<String, UserProfileExtras>> = dao.observeProfileExtras().map { list ->
        list.map { it.toDomain() }.associateBy { it.userId }
    }

    val activityNotifications: Flow<List<ActivityNotification>> =
        dao.observeActivityNotifications().map { list ->
            list.map { it.toDomain() }
        }

    val socialRelations: Flow<List<SocialRelation>> =
        dao.observeSocialRelations().map { list ->
            list.map { it.toDomain() }
        }

    val blockedUsers: Flow<List<BlockedUser>> =
        dao.observeBlockedUsers().map { list ->
            list.map { it.toDomain() }
        }

    val callState: StateFlow<CallUiState> = webRTCClient.callState
    val signalingTransportState: StateFlow<SignalingTransportState> = signalingClient.transportState

    private val _uploadProgress = MutableStateFlow<UploadProgressState?>(null)
    val uploadProgress: StateFlow<UploadProgressState?> = _uploadProgress.asStateFlow()

    private val _isLiveLocationSharing = MutableStateFlow(false)
    val isLiveLocationSharing: StateFlow<Boolean> = _isLiveLocationSharing.asStateFlow()

    private val _lastSyncMs = MutableStateFlow<Long?>(null)
    val lastSyncMs: StateFlow<Long?> = _lastSyncMs.asStateFlow()

    private val _syncError = MutableStateFlow<String?>(null)
    val syncError: StateFlow<String?> = _syncError.asStateFlow()

    private val _blockedEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val blockedEvents: SharedFlow<String> = _blockedEvents.asSharedFlow()

    private val _inAppNotifications = MutableSharedFlow<ActivityNotification>(extraBufferCapacity = 16)
    val inAppNotifications: SharedFlow<ActivityNotification> = _inAppNotifications.asSharedFlow()

    init {
        RetrofitClient.activeUserIdProvider = { _session.value?.userId }

        scope.launch {
            seenMessageKeys.addAll(sessionManager.getNotifiedMessageIds())
            processedSocialActionIds.addAll(dao.getAppliedSocialActionIds())

            launch {
                signalingClient.incomingSignals.collect { envelope ->
                    handleIncomingSignal(envelope)
                }
            }
            launch {
                signalingClient.blockedSignals.collect { msg ->
                    _blockedEvents.tryEmit(msg)
                }
            }

            sessionManager.sessionFlow.collect { saved ->
                _session.value = saved
                if (saved != null) {
                    webRTCClient.setCurrentUser(saved.userId, saved.name)
                    signalingClient.connect(saved.userId)
                    ensureMyProfileExtra(saved.userId)
                    launch {
                        val existing = dao.getUserById(saved.userId)?.toDomain()
                        val extra = dao.getProfileExtra(saved.userId)?.toDomain()
                        supabaseClient.upsertUserProfile(
                            userId = saved.userId,
                            name = saved.name,
                            phone = saved.phone,
                            deviceId = saved.deviceLockId,
                            bio = extra?.bio ?: existing?.bio.orEmpty(),
                            avatarUrl = existing?.avatarUrl.orEmpty(),
                            online = true
                        )
                    }
                    startPolling()
                } else {
                    signalingClient.disconnect()
                    webRTCClient.cleanupCallResources()
                    stopLiveLocationSharing()
                    stopPolling()
                }
            }
        }
    }

    fun setActiveChatTarget(targetId: String?) {
        activePeerTarget = targetId
        if (!targetId.isNullOrBlank()) {
            scope.launch { refreshFeed() }
        }
    }

    private suspend fun ensureMyProfileExtra(userId: String) {
        if (dao.getProfileExtra(userId) == null) {
            dao.upsertProfileExtra(
                ProfileExtraEntity(
                    userId = userId,
                    bio = "Connecting live on Hello Sir",
                    followersCount = 0,
                    followingCount = 0,
                    isFollowedByMe = false
                )
            )
        }
    }

    suspend fun register(userId: String, name: String, phone: String = ""): NetworkResult<UserSession> {
        if (sessionManager.isDeviceLocked()) {
            _session.value?.let { return NetworkResult.Success(it) }
        }
        val cleanId = userId.trim()
        val cleanName = name.trim()
        val cleanPhone = phone.trim()
        val deviceLockId = sessionManager.getOrCreateDeviceLockId()

        val authPayload = JSONObject().apply {
            put("user_id", cleanId)
            put("userId", cleanId)
            put("username", cleanId)
            put("name", cleanName)
            if (cleanPhone.isNotBlank()) put("phone", cleanPhone)
            put("device_id", deviceLockId)
            put("deviceId", deviceLockId)
        }.toString()

        return try {
            // 1. Direct login via /api/auth/login
            var authResponse = api.login(authPayload.toRequestBody(jsonMediaType))
            if (authResponse.code() == 403) {
                _blockedEvents.tryEmit(BLOCKED_MESSAGE)
                return NetworkResult.Blocked(BLOCKED_MESSAGE)
            }

            // 2. If user does not exist yet or login returned 404/401/400, register via /api/users/register
            if (!authResponse.isSuccessful) {
                authResponse = api.register(authPayload.toRequestBody(jsonMediaType))
                if (authResponse.code() == 403) {
                    _blockedEvents.tryEmit(BLOCKED_MESSAGE)
                    return NetworkResult.Blocked(BLOCKED_MESSAGE)
                }
            }

            if (!authResponse.isSuccessful) {
                val errBody = runCatching { authResponse.errorBody()?.string() }.getOrNull()
                return NetworkResult.Error(extractErrorMessage(errBody, "Registration failed (${authResponse.code()})"))
            }

            val respBody = runCatching { authResponse.body()?.string().orEmpty() }.getOrDefault("")
            val parsedUser = BackendJsonParser.parseUsers(respBody).firstOrNull()
            val resolvedId = parsedUser?.userId?.takeIf { it.isNotBlank() } ?: cleanId
            val resolvedName = parsedUser?.name?.takeIf { it.isNotBlank() } ?: cleanName
            val resolvedPhone = parsedUser?.phone?.takeIf { it.isNotBlank() } ?: cleanPhone

            // 3. Ensure profile is saved via /api/users/profile
            runCatching {
                val profileJson = JSONObject().apply {
                    put("user_id", resolvedId)
                    put("userId", resolvedId)
                    put("username", resolvedId)
                    put("name", resolvedName)
                    if (resolvedPhone.isNotBlank()) put("phone", resolvedPhone)
                    put("device_id", deviceLockId)
                }.toString()
                api.createOrUpdateProfile(profileJson.toRequestBody(jsonMediaType))
            }

            // 4. Immediately upsert profile into Supabase public.users (online = true)
            if (supabaseClient.isConfigured()) {
                supabaseClient.upsertUserProfile(
                    userId = resolvedId,
                    name = resolvedName,
                    phone = resolvedPhone,
                    deviceId = deviceLockId,
                    online = true
                )
            }

            val lockedSession = sessionManager.lockSession(resolvedId, resolvedName, resolvedPhone)
            _session.value = lockedSession
            webRTCClient.setCurrentUser(lockedSession.userId, lockedSession.name)
            signalingClient.connect(lockedSession.userId)
            ensureMyProfileExtra(lockedSession.userId)
            baselineLoaded = false
            refreshFeed()
            startPolling()
            NetworkResult.Success(lockedSession)
        } catch (e: SocketTimeoutException) {
            NetworkResult.Error("Server is waking up on Render (cold start). Please tap Connect again.")
        } catch (e: IOException) {
            NetworkResult.Error("Network connection error. Check your internet and try again.")
        } catch (e: Exception) {
            NetworkResult.Error(e.localizedMessage ?: "Unexpected error during registration.")
        }
    }

    suspend fun searchRemoteUsers(query: String): List<ChatUser> {
        val clean = query.trim().removePrefix("@")
        if (clean.isEmpty()) return emptyList()

        val found = Collections.synchronizedList(mutableListOf<ChatUser>())
        var blocked = false
        coroutineScope {
            val sDef = async {
                runCatching {
                    val searchResp = api.searchUsers(clean)
                    if (searchResp.code() == 403) {
                        blocked = true
                    } else if (searchResp.isSuccessful) {
                        found += BackendJsonParser.parseUsers(searchResp.body()?.string().orEmpty())
                    }
                }
            }
            val fDef = async {
                runCatching {
                    val findResp = api.findUser(
                        userId = clean,
                        userIdSnake = clean,
                        username = clean,
                        phone = if (clean.all { it.isDigit() || it == '+' }) clean else null
                    )
                    if (findResp.isSuccessful) {
                        found += BackendJsonParser.parseUsers(findResp.body()?.string().orEmpty())
                    }
                }
            }
            val supaSearchDef = async {
                if (supabaseClient.isConfigured()) {
                    found += supabaseClient.searchUsers(clean)
                }
            }
            val supaExactDef = async {
                if (supabaseClient.isConfigured()) {
                    found += supabaseClient.fetchUserById(clean)
                }
            }
            sDef.await()
            fDef.await()
            supaSearchDef.await()
            supaExactDef.await()
        }
        if (blocked) {
            _blockedEvents.tryEmit(BLOCKED_MESSAGE)
            return emptyList()
        }

        val existingMap = dao.getAllUsers().associateBy { it.userId.lowercase(Locale.US) }
        val merged = mergeUserLists(found, existingMap)
        if (merged.isNotEmpty()) {
            dao.upsertUsers(merged.map { UserEntity.fromDomain(it) })
            syncUserBiosToExtras(merged)
        }
        return merged
    }

    suspend fun fetchAndCacheUser(userId: String) {
        val clean = userId.trim().removePrefix("@")
        if (clean.isEmpty()) return
        val found = Collections.synchronizedList(mutableListOf<ChatUser>())
        val remotePosts = Collections.synchronizedList(mutableListOf<SocialPost>())
        val remoteFollows = Collections.synchronizedList(mutableListOf<SocialRelation>())

        coroutineScope {
            val a1 = async {
                runCatching {
                    val resp = api.findUser(userId = clean, userIdSnake = clean, username = clean)
                    if (resp.isSuccessful) {
                        found += BackendJsonParser.parseUsers(resp.body()?.string().orEmpty())
                    }
                }
            }
            val a2 = async {
                if (supabaseClient.isConfigured()) {
                    found += supabaseClient.fetchUserById(clean)
                    found += supabaseClient.searchUsers(clean)
                }
            }
            val p1 = async {
                runCatching {
                    val userPostsResp = api.getUserPosts(clean)
                    if (userPostsResp.isSuccessful) {
                        remotePosts += BackendJsonParser.parseSocialPosts(userPostsResp.body()?.string().orEmpty())
                    }
                }
            }
            val p2 = async {
                runCatching {
                    val queryPostsResp = api.getPosts(userId = clean)
                    if (queryPostsResp.isSuccessful) {
                        remotePosts += BackendJsonParser.parseSocialPosts(queryPostsResp.body()?.string().orEmpty())
                    }
                }
            }
            val p3 = async {
                if (supabaseClient.isConfigured()) {
                    remotePosts += supabaseClient.fetchSocialPostsByAuthor(clean)
                }
            }
            val f1 = async {
                if (supabaseClient.isConfigured()) {
                    remoteFollows += supabaseClient.fetchFollowsForUser(clean)
                }
            }
            a1.await(); a2.await(); p1.await(); p2.await(); p3.await(); f1.await()
        }

        if (found.isNotEmpty()) {
            val existingMap = dao.getAllUsers().associateBy { it.userId.lowercase(Locale.US) }
            val merged = mergeUserLists(found, existingMap)
            dao.upsertUsers(merged.map { UserEntity.fromDomain(it) })
            syncUserBiosToExtras(merged)
        }
        if (remotePosts.isNotEmpty()) {
            mergeAndUpsertRemotePosts(remotePosts.distinctBy { it.id })
        }
        if (remoteFollows.isNotEmpty()) {
            dao.upsertSocialRelations(
                remoteFollows.map { SocialRelationEntity(it.followerId, it.followingId, it.timestampMs) }
            )
            recalculateFollowExtras(_session.value?.userId)
        }
    }

    suspend fun refreshFeed(): NetworkResult<FeedPayload> {
        val currentUser = _session.value ?: return NetworkResult.Error("Not logged in.")
        return try {
            // 1. Query Render (/api/users, /api/posts) AND Supabase (users, posts, follows, likes, comments, blocks) in parallel
            var renderUsersOk = false
            var renderBlocked = false
            var renderUsersErrorCode: Int? = null
            var rawUsers = ""

            val allUsers = Collections.synchronizedList(mutableListOf<ChatUser>())
            val collectedMessages = Collections.synchronizedList(mutableListOf<ChatMessage>())
            val collectedSignals = Collections.synchronizedList(mutableListOf<SignalingEnvelope>())
            val collectedPosts = Collections.synchronizedList(mutableListOf<SocialPost>())
            val collectedActions = Collections.synchronizedList(mutableListOf<SocialActionEnvelope>())

            var supabaseUsersOk = false
            var supabaseFollowCounts: Map<String, Pair<Int, Int>> = emptyMap()
            var supabaseFollows: List<SocialRelation>? = null
            var supabaseLikes: List<com.example.data.network.SupabasePostLike> = emptyList()
            var supabaseComments: List<SocialComment> = emptyList()
            var supabaseBlocks: List<BlockedUser> = emptyList()

            coroutineScope {
                val rUsersDef = async {
                    runCatching {
                        val resp = api.getUsers()
                        if (resp.code() == 403) {
                            renderBlocked = true
                        } else if (resp.isSuccessful) {
                            renderUsersOk = true
                            rawUsers = resp.body()?.string().orEmpty()
                        } else {
                            renderUsersErrorCode = resp.code()
                        }
                    }
                }
                val rPostsDef = async {
                    runCatching {
                        val postsResp = api.getPosts()
                        if (postsResp.isSuccessful) {
                            collectedPosts += BackendJsonParser.parseSocialPosts(postsResp.body()?.string().orEmpty())
                        }
                    }
                }
                val supaPresenceDef = async {
                    if (supabaseClient.isConfigured()) {
                        supabaseClient.updateUserPresence(currentUser.userId, online = true)
                    }
                }
                val supaUsersDef = async {
                    if (supabaseClient.isConfigured()) {
                        val raw = supabaseClient.fetchUsersRaw()
                        if (raw != null) {
                            supabaseUsersOk = true
                            allUsers += SupabaseRestClient.parseSupabaseUsers(raw)
                            supabaseFollowCounts = SupabaseRestClient.parseSupabaseUserFollowCounts(raw)
                        }
                    }
                }
                val supaPostsDef = async {
                    if (supabaseClient.isConfigured()) {
                        collectedPosts += supabaseClient.fetchSocialPosts()
                    }
                }
                val supaFollowsDef = async {
                    if (supabaseClient.isConfigured()) {
                        supabaseFollows = supabaseClient.fetchAllFollows()
                    }
                }
                val supaLikesDef = async {
                    if (supabaseClient.isConfigured()) {
                        supabaseLikes = supabaseClient.fetchRecentPostLikes()
                    }
                }
                val supaCommentsDef = async {
                    if (supabaseClient.isConfigured()) {
                        supabaseComments = supabaseClient.fetchRecentPostComments()
                    }
                }
                val supaBlocksDef = async {
                    if (supabaseClient.isConfigured()) {
                        supabaseBlocks = supabaseClient.fetchBlocksForUser(currentUser.userId)
                    }
                }

                rUsersDef.await()
                rPostsDef.await()
                supaPresenceDef.await()
                supaUsersDef.await()
                supaPostsDef.await()
                supaFollowsDef.await()
                supaLikesDef.await()
                supaCommentsDef.await()
                supaBlocksDef.await()
            }

            if (renderBlocked) {
                _blockedEvents.tryEmit(BLOCKED_MESSAGE)
                return NetworkResult.Blocked(BLOCKED_MESSAGE)
            }

            if (!renderUsersOk && !supabaseUsersOk) {
                val err = if (renderUsersErrorCode != null) {
                    "Sync error ($renderUsersErrorCode)"
                } else {
                    "Unable to reach server. Retrying…"
                }
                _syncError.value = err
                return NetworkResult.Error(err)
            }

            val parsedUsersFeed = if (rawUsers.isNotBlank()) {
                val parsedUsersFromUsersApi = BackendJsonParser.parseUsers(rawUsers)
                val feedFromUsers = BackendJsonParser.parseFeed(rawUsers)
                allUsers += parsedUsersFromUsersApi
                if (feedFromUsers.users.isNotEmpty()) {
                    allUsers += feedFromUsers.users
                }
                collectedMessages += feedFromUsers.messages
                collectedSignals += feedFromUsers.signals
                collectedPosts += feedFromUsers.posts
                collectedActions += feedFromUsers.socialActions
                feedFromUsers
            } else {
                null
            }

            val existingMap = dao.getAllUsers().associateBy { it.userId.lowercase(Locale.US) }
            val dedupedUsers = mergeUserLists(allUsers, existingMap)

            if (dedupedUsers.isNotEmpty()) {
                dao.upsertUsers(dedupedUsers.map { UserEntity.fromDomain(it) })
                syncUserBiosToExtras(dedupedUsers)
            }

            // Reconcile blocks from Supabase
            for (blk in supabaseBlocks) {
                dao.upsertBlockedUser(
                    BlockedUserEntity(
                        blockedUserId = blk.userId,
                        blockedName = blk.name,
                        timestampMs = blk.timestampMs
                    )
                )
            }

            // 2. Poll global broadcast ("all"), active chat, and peer threads on Render in bounded parallel batches
            val peerIdsToPoll = linkedSetOf(BROADCAST_TARGET_ID)
            activePeerTarget?.takeIf { it.isNotBlank() }?.let { peerIdsToPoll.add(it) }
            val existingUsers = dedupedUsers.ifEmpty { dao.getAllUsers().map { it.toDomain() } }
            existingUsers
                .filterNot { it.userId.equals(currentUser.userId, ignoreCase = true) }
                .sortedByDescending { it.lastSeenEpochMs ?: 0L }
                .forEach { peerIdsToPoll.add(it.userId) }

            var blockedByPeerPoll = false
            val semaphore = Semaphore(4)
            coroutineScope {
                peerIdsToPoll.map { peerId ->
                    async {
                        semaphore.withPermit {
                            val msgResp = runCatching {
                                api.getMessagesWithPeer(peerId = peerId, userId = currentUser.userId)
                            }.getOrNull() ?: return@withPermit

                            if (msgResp.code() == 403) {
                                blockedByPeerPoll = true
                                return@withPermit
                            }
                            if (msgResp.isSuccessful) {
                                val bodyStr = msgResp.body()?.string().orEmpty()
                                val feed = BackendJsonParser.parseFeed(bodyStr)
                                collectedMessages += feed.messages
                                collectedSignals += feed.signals
                                collectedPosts += feed.posts
                                collectedActions += feed.socialActions
                            }
                        }
                    }
                }.awaitAll()
            }

            if (blockedByPeerPoll) {
                _blockedEvents.tryEmit(BLOCKED_MESSAGE)
                return NetworkResult.Blocked(BLOCKED_MESSAGE)
            }

            if (collectedSignals.isNotEmpty()) {
                signalingClient.onRestSignalsReceived(collectedSignals)
            }
            val finalMessages = collectedMessages.distinctBy { it.dedupeKey }.sortedBy { it.timestampMs }
            if (finalMessages.isNotEmpty()) {
                dao.upsertMessages(finalMessages.map { MessageEntity.fromDomain(it) })
            }
            val finalPosts = collectedPosts.distinctBy { it.id }
            if (finalPosts.isNotEmpty()) {
                mergeAndUpsertRemotePosts(finalPosts)
            }
            if (collectedActions.isNotEmpty()) {
                applyIncomingSocialActions(
                    collectedActions.distinctBy { it.actionId }.sortedBy { it.timestampMs }
                )
            }

            // Reconcile live Supabase follows, likes, comments & user follow counts
            reconcileSupabaseSocialState(
                currentUser = currentUser,
                users = dedupedUsers,
                followCounts = supabaseFollowCounts,
                remoteFollows = supabaseFollows,
                remoteLikes = supabaseLikes,
                remoteComments = supabaseComments
            )

            _lastSyncMs.value = System.currentTimeMillis()
            _syncError.value = null

            processIncomingNotifications(dedupedUsers, finalMessages)
            NetworkResult.Success(
                FeedPayload(
                    users = dedupedUsers,
                    messages = finalMessages,
                    signals = collectedSignals.toList(),
                    posts = finalPosts,
                    socialActions = collectedActions.toList()
                )
            )
        } catch (e: SocketTimeoutException) {
            val msg = "Server is waking up / timed out while syncing."
            _syncError.value = msg
            NetworkResult.Error(msg)
        } catch (e: IOException) {
            val msg = "Unable to reach server. Retrying…"
            _syncError.value = msg
            NetworkResult.Error(msg)
        } catch (e: Exception) {
            val msg = e.localizedMessage ?: "Failed to parse server response."
            _syncError.value = msg
            NetworkResult.Error(msg)
        }
    }

    private suspend fun mergeAndUpsertRemotePosts(remotePosts: List<SocialPost>) {
        if (remotePosts.isEmpty()) return
        for (rawRemote in remotePosts) {
            val remote = rawRemote.copy(authorId = normalizeId(rawRemote.authorId))
            val local = dao.getPostById(remote.id)?.toDomain()
            if (local == null) {
                dao.upsertSocialPost(SocialPostEntity.fromDomain(remote))
            } else {
                val lowerUrl = remote.mediaUri.lowercase(Locale.US).substringBefore('?')
                val remoteLooksVideo = remote.mediaType == SocialMediaType.REEL ||
                    lowerUrl.contains("/video/upload/") ||
                    listOf(".mp4", ".mov", ".webm", ".mkv", ".m4v").any { lowerUrl.endsWith(it) }
                val resolvedMediaType = if (remoteLooksVideo) SocialMediaType.REEL else local.mediaType

                val merged = local.copy(
                    authorId = normalizeId(local.authorId).ifBlank { remote.authorId },
                    authorName = remote.authorName.ifBlank { local.authorName },
                    mediaType = resolvedMediaType,
                    mediaUri = remote.mediaUri.ifBlank { local.mediaUri },
                    inlineImageBase64 = if (remote.mediaUri.startsWith("http", true)) {
                        local.inlineImageBase64
                    } else {
                        remote.inlineImageBase64.ifBlank { local.inlineImageBase64 }
                    },
                    caption = remote.caption.ifBlank { local.caption },
                    timestampMs = if (local.timestampMs > 0L) local.timestampMs else remote.timestampMs,
                    likeCount = maxOf(local.likeCount, remote.likeCount),
                    commentCount = maxOf(local.commentCount, remote.commentCount),
                    shareCount = maxOf(local.shareCount, remote.shareCount),
                    reachCount = maxOf(local.reachCount, remote.reachCount)
                )
                dao.upsertSocialPost(SocialPostEntity.fromDomain(merged))
            }
        }
    }

    private suspend fun reconcileSupabaseSocialState(
        currentUser: UserSession,
        users: List<ChatUser>,
        followCounts: Map<String, Pair<Int, Int>>,
        remoteFollows: List<SocialRelation>?,
        remoteLikes: List<com.example.data.network.SupabasePostLike>,
        remoteComments: List<SocialComment>
    ) {
        val blockedIds = dao.getBlockedUserIds().map { normalizeId(it).lowercase(Locale.US) }.toSet()
        val userMap = users.associateBy { normalizeId(it.userId).lowercase(Locale.US) }

        val nowMs = System.currentTimeMillis()
        pendingFollowMutations.entries.removeIf { nowMs - it.value.second > 12_000L }

        // 1. Reconcile follows from public.follows
        if (remoteFollows != null) {
            val normalizedRemote = remoteFollows.mapNotNull { rel ->
                val f = normalizeId(rel.followerId)
                val g = normalizeId(rel.followingId)
                if (f.isBlank() || g.isBlank() || f.equals(g, ignoreCase = true)) null
                else rel.copy(followerId = f, followingId = g)
            }
            val localRelations = dao.getAllSocialRelations()
            val remoteKeys = normalizedRemote.map {
                "${it.followerId.lowercase(Locale.US)}|${it.followingId.lowercase(Locale.US)}"
            }.toSet()
            for (rel in localRelations) {
                val key = "${normalizeId(rel.followerId).lowercase(Locale.US)}|${normalizeId(rel.followingId).lowercase(Locale.US)}"
                val pendingFollow = pendingFollowMutations[key]?.first
                if (!remoteKeys.contains(key) && pendingFollow != true) {
                    dao.deleteSocialRelation(rel.followerId, rel.followingId)
                }
            }
            val relationsToUpsert = normalizedRemote.filter { rel ->
                val key = "${rel.followerId.lowercase(Locale.US)}|${rel.followingId.lowercase(Locale.US)}"
                pendingFollowMutations[key]?.first != false
            }
            if (relationsToUpsert.isNotEmpty()) {
                dao.upsertSocialRelations(
                    relationsToUpsert.map { SocialRelationEntity(it.followerId, it.followingId, it.timestampMs) }
                )
            }
            for (rel in relationsToUpsert) {
                if (!rel.followerId.equals(currentUser.userId, true) &&
                    rel.followingId.equals(currentUser.userId, true) &&
                    !blockedIds.contains(rel.followerId.lowercase(Locale.US))
                ) {
                    val actionKey = "supa_follow_${rel.followerId.lowercase(Locale.US)}_${rel.followingId.lowercase(Locale.US)}"
                    if (processedSocialActionIds.add(actionKey)) {
                        val inserted = dao.markSocialActionApplied(AppliedSocialActionEntity(actionKey))
                        if (inserted != -1L && baselineLoaded) {
                            val actorName = userMap[rel.followerId.lowercase(Locale.US)]?.name ?: rel.followerId
                            emitActivityNotification(
                                ActivityNotification(
                                    id = actionKey,
                                    type = ActivityType.FOLLOW,
                                    actorId = rel.followerId,
                                    actorName = actorName,
                                    postSnippet = "Started following you",
                                    timestampMs = rel.timestampMs
                                )
                            )
                        }
                    }
                }
            }
        }

        // Apply user follow counts + recalculate authoritative local relations
        for ((uid, counts) in followCounts) {
            val cleanUid = normalizeId(uid)
            val existing = dao.getProfileExtra(cleanUid)?.toDomain() ?: UserProfileExtras(userId = cleanUid)
            dao.upsertProfileExtra(
                ProfileExtraEntity.fromDomain(
                    existing.copy(
                        followersCount = maxOf(existing.followersCount, counts.first),
                        followingCount = maxOf(existing.followingCount, counts.second)
                    )
                )
            )
        }
        recalculateFollowExtras(currentUser.userId, allowDecrease = remoteFollows != null)

        // 2. Reconcile likes from public.post_likes
        if (remoteLikes.isNotEmpty()) {
            val likesByPost = remoteLikes.groupBy { it.postId }
            for ((postId, likes) in likesByPost) {
                val post = dao.getPostById(postId)?.toDomain() ?: continue
                val likedByMe = likes.any { it.userId.equals(currentUser.userId, true) }
                dao.upsertSocialPost(
                    SocialPostEntity.fromDomain(
                        post.copy(
                            likeCount = maxOf(post.likeCount, likes.size),
                            isLikedByMe = post.isLikedByMe || likedByMe
                        )
                    )
                )
                if (post.authorId.equals(currentUser.userId, true)) {
                    for (like in likes) {
                        if (!like.userId.equals(currentUser.userId, true) &&
                            !blockedIds.contains(like.userId.lowercase(Locale.US))
                        ) {
                            val actionKey = "supa_like_${postId}_${like.userId.lowercase(Locale.US)}"
                            if (processedSocialActionIds.add(actionKey)) {
                                val inserted = dao.markSocialActionApplied(AppliedSocialActionEntity(actionKey))
                                if (inserted != -1L && baselineLoaded) {
                                    val actorName = userMap[like.userId.lowercase(Locale.US)]?.name ?: like.userId
                                    emitActivityNotification(
                                        ActivityNotification(
                                            id = actionKey,
                                            type = ActivityType.LIKE,
                                            actorId = like.userId,
                                            actorName = actorName,
                                            postId = postId,
                                            postSnippet = post.caption.take(48),
                                            timestampMs = like.timestampMs
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. Reconcile comments from public.post_comments
        if (remoteComments.isNotEmpty()) {
            dao.insertComments(remoteComments.map { SocialCommentEntity.fromDomain(it) })
            val commentsByPost = remoteComments.groupBy { it.postId }
            for ((postId, cmts) in commentsByPost) {
                val post = dao.getPostById(postId)?.toDomain() ?: continue
                if (cmts.size > post.commentCount) {
                    dao.upsertSocialPost(
                        SocialPostEntity.fromDomain(post.copy(commentCount = cmts.size))
                    )
                }
                if (post.authorId.equals(currentUser.userId, true)) {
                    for (cmt in cmts) {
                        if (!cmt.authorId.equals(currentUser.userId, true) &&
                            !blockedIds.contains(cmt.authorId.lowercase(Locale.US))
                        ) {
                            val actionKey = "supa_cmt_${cmt.id}"
                            if (processedSocialActionIds.add(actionKey) && processedSocialActionIds.add(cmt.id)) {
                                val inserted = dao.markSocialActionApplied(AppliedSocialActionEntity(actionKey))
                                dao.markSocialActionApplied(AppliedSocialActionEntity(cmt.id))
                                if (inserted != -1L && baselineLoaded) {
                                    emitActivityNotification(
                                        ActivityNotification(
                                            id = actionKey,
                                            type = ActivityType.COMMENT,
                                            actorId = cmt.authorId,
                                            actorName = cmt.authorName,
                                            postId = postId,
                                            postSnippet = cmt.text.take(60),
                                            timestampMs = cmt.timestampMs
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun recalculateFollowExtras(currentUserId: String?, allowDecrease: Boolean = true) {
        val allRelations = dao.getAllSocialRelations()
        val followersMap = allRelations.groupBy { normalizeId(it.followingId).lowercase(Locale.US) }
        val followingMap = allRelations.groupBy { normalizeId(it.followerId).lowercase(Locale.US) }
        val cleanMe = currentUserId?.let { normalizeId(it) }
        val myFollowedSet = if (!cleanMe.isNullOrBlank()) {
            allRelations
                .filter { normalizeId(it.followerId).equals(cleanMe, ignoreCase = true) }
                .map { normalizeId(it.followingId).lowercase(Locale.US) }
                .toSet()
        } else {
            emptySet()
        }

        val canonicalByLower = linkedMapOf<String, String>()
        for (u in dao.getAllUsers()) {
            val clean = normalizeId(u.userId)
            if (clean.isNotBlank()) canonicalByLower.putIfAbsent(clean.lowercase(Locale.US), clean)
        }
        for (rel in allRelations) {
            val f = normalizeId(rel.followerId)
            val g = normalizeId(rel.followingId)
            if (f.isNotBlank()) canonicalByLower.putIfAbsent(f.lowercase(Locale.US), f)
            if (g.isNotBlank()) canonicalByLower.putIfAbsent(g.lowercase(Locale.US), g)
        }

        for ((lowerKey, canonicalUid) in canonicalByLower) {
            val fCount = followersMap[lowerKey].orEmpty()
                .distinctBy { normalizeId(it.followerId).lowercase(Locale.US) }
                .size
            val ingCount = followingMap[lowerKey].orEmpty()
                .distinctBy { normalizeId(it.followingId).lowercase(Locale.US) }
                .size
            val existing = dao.getProfileExtra(canonicalUid)?.toDomain()
                ?: UserProfileExtras(userId = canonicalUid)
            val followedByMe = myFollowedSet.contains(lowerKey)
            val nextFollowersCount = if (allowDecrease) fCount else maxOf(existing.followersCount, fCount)
            val nextFollowingCount = if (allowDecrease) ingCount else maxOf(existing.followingCount, ingCount)

            if (existing.followersCount != nextFollowersCount ||
                existing.followingCount != nextFollowingCount ||
                existing.isFollowedByMe != followedByMe
            ) {
                dao.upsertProfileExtra(
                    ProfileExtraEntity.fromDomain(
                        existing.copy(
                            followersCount = nextFollowersCount,
                            followingCount = nextFollowingCount,
                            isFollowedByMe = followedByMe
                        )
                    )
                )
            }
        }
    }

    private suspend fun emitActivityNotification(item: ActivityNotification) {
        dao.insertActivityNotification(ActivityNotificationEntity.fromDomain(item))
        _inAppNotifications.tryEmit(item)
        notificationHelper.showSocialActivityNotification(item)
    }

    private fun mergeUserLists(
        incoming: List<ChatUser>,
        existingMap: Map<String, UserEntity>
    ): List<ChatUser> {
        val mergedById = linkedMapOf<String, ChatUser>()
        for (user in incoming) {
            if (user.userId.isBlank()) continue
            val key = user.userId.lowercase(Locale.US)
            val prev = mergedById[key] ?: existingMap[key]?.toDomain()
            mergedById[key] = if (prev == null) {
                user
            } else {
                ChatUser(
                    userId = user.userId,
                    name = user.name.ifBlank { prev.name },
                    lastSeenEpochMs = maxOfNullable(user.lastSeenEpochMs, prev.lastSeenEpochMs),
                    explicitOnline = user.explicitOnline ?: prev.explicitOnline,
                    statusText = user.statusText ?: prev.statusText,
                    avatarUrl = user.avatarUrl?.takeIf { it.isNotBlank() } ?: prev.avatarUrl,
                    bio = user.bio?.takeIf { it.isNotBlank() } ?: prev.bio,
                    phone = user.phone?.takeIf { it.isNotBlank() } ?: prev.phone
                )
            }
        }
        return mergedById.values.toList()
    }

    private fun maxOfNullable(a: Long?, b: Long?): Long? = when {
        a != null && b != null -> maxOf(a, b)
        a != null -> a
        else -> b
    }

    private suspend fun syncUserBiosToExtras(users: List<ChatUser>) {
        for (u in users) {
            val incomingBio = u.bio?.takeIf { it.isNotBlank() } ?: continue
            val existing = dao.getProfileExtra(u.userId)?.toDomain() ?: UserProfileExtras(userId = u.userId)
            if (existing.bio != incomingBio) {
                dao.upsertProfileExtra(ProfileExtraEntity.fromDomain(existing.copy(bio = incomingBio)))
            }
        }
    }

    // ==================== Chat Messaging ====================

    suspend fun sendTextMessage(receiver: String, text: String): NetworkResult<Unit> {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return NetworkResult.Error("Message cannot be empty.")
        return sendOutgoingMessage(
            receiver = receiver,
            wireText = cleanText,
            displayText = cleanText,
            kind = MessageKind.TEXT
        )
    }

    suspend fun sendLocationMessage(receiver: String, location: LocationPayload): NetworkResult<Unit> {
        val wireText = BackendJsonParser.encodeLocation(location)
        val displayText = if (location.isLive) "Live GPS Location" else "Shared Location"
        return sendOutgoingMessage(
            receiver = receiver,
            wireText = wireText,
            displayText = displayText,
            kind = MessageKind.LOCATION,
            location = location
        )
    }

    suspend fun sendMediaMessage(receiver: String, uri: Uri, forcedKind: MessageKind?): NetworkResult<Unit> {
        val currentUser = _session.value ?: return NetworkResult.Error("Not logged in.")
        val inspected = MediaHelper.inspectPickedUri(appContext, uri, forcedKind)
        val uploadId = ("chat_upload_${System.currentTimeMillis()}").hashCode()
        val label = when (inspected.kind) {
            MessageKind.VIDEO -> "Uploading video…"
            MessageKind.IMAGE -> "Uploading photo…"
            MessageKind.AUDIO -> "Uploading audio…"
            else -> "Uploading file…"
        }
        val uploaded = try {
            _uploadProgress.value = UploadProgressState(label, 0)
            notificationHelper.showUploadProgress(uploadId, label, 0)
            mediaUploadService.uploadUri(
                uri = uri,
                fileName = inspected.displayName,
                mimeType = inspected.mimeType,
                userId = currentUser.userId,
                mediaTypeTag = inspected.kind.name.lowercase(Locale.US),
                onProgress = { pct ->
                    _uploadProgress.value = UploadProgressState(label, pct)
                    notificationHelper.showUploadProgress(uploadId, label, pct)
                }
            )
        } finally {
            _uploadProgress.value = null
            notificationHelper.completeUploadNotification(uploadId, label, success = false)
        }
        val finalPayload = if (uploaded != null) {
            notificationHelper.completeUploadNotification(uploadId, label, success = true)
            val compactThumb = if (uploaded.remoteUrl.contains("res.cloudinary.com", true)) "" else inspected.inlineDataBase64
            inspected.copy(localUri = uploaded.remoteUrl, inlineDataBase64 = compactThumb)
        } else {
            inspected
        }
        val wireText = BackendJsonParser.encodeMedia(finalPayload)
        return sendOutgoingMessage(
            receiver = receiver,
            wireText = wireText,
            displayText = finalPayload.displayName,
            kind = finalPayload.kind,
            media = finalPayload
        )
    }

    suspend fun sendSharedPostToChat(targetUserId: String, post: SocialPost): NetworkResult<Unit> {
        return when (post.mediaType) {
            SocialMediaType.REEL -> {
                if (post.mediaUri.isNotBlank()) {
                    val captionTitle = post.caption.ifBlank { "Reel by ${post.authorName}" }
                    val mediaPayload = MediaPayload(
                        kind = MessageKind.VIDEO,
                        displayName = captionTitle,
                        mimeType = "video/mp4",
                        sizeBytes = 0L,
                        localUri = post.mediaUri,
                        inlineDataBase64 = if (post.mediaUri.contains("res.cloudinary.com", true)) "" else post.inlineImageBase64
                    )
                    sendOutgoingMessage(
                        receiver = targetUserId,
                        wireText = BackendJsonParser.encodeMedia(mediaPayload),
                        displayText = captionTitle,
                        kind = MessageKind.VIDEO,
                        media = mediaPayload
                    )
                } else {
                    sendTextMessage(targetUserId, "🎬 Shared ${post.authorName}'s Reel: ${post.caption}")
                }
            }

            SocialMediaType.PHOTO -> {
                if (post.mediaUri.isNotBlank() || post.inlineImageBase64.isNotBlank()) {
                    val title = post.caption.ifBlank { "Photo by ${post.authorName}" }
                    val mediaPayload = MediaPayload(
                        kind = MessageKind.IMAGE,
                        displayName = title,
                        mimeType = "image/jpeg",
                        sizeBytes = 0L,
                        localUri = post.mediaUri,
                        inlineDataBase64 = if (post.mediaUri.startsWith("http", true)) "" else post.inlineImageBase64
                    )
                    sendOutgoingMessage(
                        receiver = targetUserId,
                        wireText = BackendJsonParser.encodeMedia(mediaPayload),
                        displayText = title,
                        kind = MessageKind.IMAGE,
                        media = mediaPayload
                    )
                } else {
                    sendTextMessage(targetUserId, "🖼️ Shared ${post.authorName}'s Photo: ${post.caption}")
                }
            }

            SocialMediaType.QUOTE -> {
                val text = buildString {
                    append("✨ ${post.authorName}'s Quote")
                    if (post.caption.isNotBlank()) append(":\n${post.caption}")
                }
                sendTextMessage(targetUserId, text)
            }
        }
    }

    suspend fun deleteChatMessage(message: ChatMessage): NetworkResult<Unit> {
        val currentUser = _session.value ?: return NetworkResult.Error("Not logged in.")
        dao.deleteMessage(message.dedupeKey, message.id)
        if (message.id.startsWith("local_")) {
            return NetworkResult.Success(Unit)
        }
        return try {
            val response = api.deleteMessage(message.id, currentUser.userId)
            if (response.code() == 403) {
                _blockedEvents.tryEmit(BLOCKED_MESSAGE)
                return NetworkResult.Blocked(BLOCKED_MESSAGE)
            }
            NetworkResult.Success(Unit)
        } catch (e: IOException) {
            NetworkResult.Error("Deleted locally; server unreachable.")
        }
    }

    private suspend fun sendOutgoingMessage(
        receiver: String,
        wireText: String,
        displayText: String,
        kind: MessageKind,
        location: LocationPayload? = null,
        media: MediaPayload? = null
    ): NetworkResult<Unit> {
        val currentUser = _session.value ?: return NetworkResult.Error("Not logged in.")
        val target = receiver.trim()
        val now = System.currentTimeMillis()
        val localId = "local_${now}_${UUID.randomUUID().toString().take(6)}"

        val optimisticMsg = ChatMessage(
            id = localId,
            sender = currentUser.userId,
            senderName = currentUser.name,
            receiver = target,
            text = displayText,
            timestampMs = now,
            kind = kind,
            deliveryStatus = MessageDeliveryStatus.PENDING,
            location = location,
            media = media
        )
        seenMessageKeys.add(optimisticMsg.dedupeKey)
        dao.insertMessage(MessageEntity.fromDomain(optimisticMsg))
        markThreadAsRead(target)

        val mediaUrl = media?.localUri?.takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        }
        val msgTypeStr = when (kind) {
            MessageKind.TEXT -> "text"
            MessageKind.IMAGE -> "image"
            MessageKind.VIDEO -> "video"
            MessageKind.AUDIO -> "audio"
            MessageKind.DOCUMENT -> "document"
            MessageKind.LOCATION -> "location"
        }

        val json = JSONObject().apply {
            put("sender_id", currentUser.userId)
            put("senderId", currentUser.userId)
            put("sender", currentUser.userId)
            put("receiver_id", target)
            put("receiverId", target)
            put("receiver", target)
            put("message", wireText)
            put("text", wireText)
            put("content", wireText)
            if (mediaUrl != null) {
                put("media_url", mediaUrl)
                put("mediaUrl", mediaUrl)
            }
            put("msg_type", msgTypeStr)
            put("type", msgTypeStr)
            if (location != null) {
                put("latitude", location.latitude)
                put("longitude", location.longitude)
                put("location_label", location.label)
                put("locationLabel", location.label)
            }
            put("timestamp", now)
            put("is_read", false)
            put("isRead", false)
        }.toString()

        return try {
            val response = api.sendMessage(json.toRequestBody(jsonMediaType))
            if (response.code() == 403) {
                dao.deleteMessage(optimisticMsg.dedupeKey)
                _blockedEvents.tryEmit(BLOCKED_MESSAGE)
                return NetworkResult.Blocked(BLOCKED_MESSAGE)
            }
            if (!response.isSuccessful) {
                val errBody = runCatching { response.errorBody()?.string() }.getOrNull()
                return NetworkResult.Error(extractErrorMessage(errBody, "Failed to send (${response.code()})"))
            }

            dao.insertMessage(
                MessageEntity.fromDomain(
                    optimisticMsg.copy(deliveryStatus = MessageDeliveryStatus.SENT)
                )
            )
            refreshFeed()
            NetworkResult.Success(Unit)
        } catch (e: SocketTimeoutException) {
            NetworkResult.Error("Server timed out (cold start). Message kept locally; retry shortly.")
        } catch (e: IOException) {
            NetworkResult.Error("Network unavailable. Message queued locally.")
        } catch (e: Exception) {
            NetworkResult.Error(e.localizedMessage ?: "Failed to send message.")
        }
    }

    suspend fun markThreadAsRead(threadId: String) {
        val currentUser = _session.value ?: return
        val now = System.currentTimeMillis()
        dao.markThreadRead(ThreadReadEntity(threadId = threadId, lastReadMs = now))

        if (threadId != BROADCAST_TARGET_ID && !threadId.equals(currentUser.userId, ignoreCase = true)) {
            scope.launch {
                runCatching {
                    val body = JSONObject().apply {
                        put("userId", currentUser.userId)
                        put("user_id", currentUser.userId)
                        put("is_read", true)
                        put("isRead", true)
                    }.toString()
                    api.markMessagesRead(threadId, body.toRequestBody(jsonMediaType))
                }
                signalingClient.sendSignal(
                    SignalingEnvelope(
                        signalId = "read_${currentUser.userId}_${threadId}_${now / 3000}",
                        type = "read_receipt",
                        sender = currentUser.userId,
                        senderName = currentUser.name,
                        receiver = threadId,
                        timestampMs = now
                    )
                )
            }
        }
    }

    // ==================== Social Media Actions ====================

    private suspend fun recordActionId(actionId: String) {
        processedSocialActionIds.add(actionId)
        dao.markSocialActionApplied(AppliedSocialActionEntity(actionId))
    }

    suspend fun createSocialPost(
        mediaType: SocialMediaType,
        mediaUri: Uri?,
        caption: String,
        shayariTag: String = ""
    ): NetworkResult<SocialPost> {
        val me = _session.value ?: return NetworkResult.Error("Not logged in.")
        var resolvedRemoteUrl = ""
        var compactThumbnailBase64 = ""
        val uploadId = ("post_upload_${System.currentTimeMillis()}").hashCode()
        val uploadLabel = when (mediaType) {
            SocialMediaType.REEL -> "Uploading Reel…"
            SocialMediaType.PHOTO -> "Uploading Photo…"
            SocialMediaType.QUOTE -> "Publishing Quote…"
        }

        try {
            if (mediaUri != null) {
                val forced = when (mediaType) {
                    SocialMediaType.PHOTO -> MessageKind.IMAGE
                    SocialMediaType.REEL -> MessageKind.VIDEO
                    SocialMediaType.QUOTE -> null
                }
                _uploadProgress.value = UploadProgressState(uploadLabel, 2)
                notificationHelper.showUploadProgress(uploadId, uploadLabel, 2)

                val inspected = MediaHelper.inspectPickedUri(appContext, mediaUri, forced)
                val uploaded = mediaUploadService.uploadUri(
                    uri = mediaUri,
                    fileName = inspected.displayName,
                    mimeType = inspected.mimeType,
                    userId = me.userId,
                    mediaTypeTag = mediaType.name.lowercase(Locale.US),
                    onProgress = { pct ->
                        val clamped = pct.coerceIn(0, 99)
                        _uploadProgress.value = UploadProgressState(uploadLabel, clamped)
                        notificationHelper.showUploadProgress(uploadId, uploadLabel, clamped)
                    }
                )

                if (mediaType == SocialMediaType.REEL) {
                    if (uploaded == null || uploaded.remoteUrl.isBlank()) {
                        notificationHelper.completeUploadNotification(uploadId, uploadLabel, success = false)
                        return NetworkResult.Error("Reel video upload failed. Check internet connection and try again.")
                    }
                    resolvedRemoteUrl = uploaded.remoteUrl
                    // Keep wire payload ultra-light when Cloudinary can serve poster frames directly
                    compactThumbnailBase64 = if (
                        resolvedRemoteUrl.contains("res.cloudinary.com", ignoreCase = true) ||
                        inspected.inlineDataBase64.length > 14_000
                    ) {
                        ""
                    } else {
                        inspected.inlineDataBase64
                    }
                } else if (mediaType == SocialMediaType.PHOTO) {
                    if (uploaded != null && uploaded.remoteUrl.isNotBlank()) {
                        resolvedRemoteUrl = uploaded.remoteUrl
                        compactThumbnailBase64 = ""
                    } else if (inspected.inlineDataBase64.isNotBlank()) {
                        compactThumbnailBase64 = inspected.inlineDataBase64
                    } else {
                        notificationHelper.completeUploadNotification(uploadId, uploadLabel, success = false)
                        return NetworkResult.Error("Photo upload failed. Please try another photo.")
                    }
                }
            }

            _uploadProgress.value = UploadProgressState("Publishing…", 99)
            notificationHelper.showUploadProgress(uploadId, uploadLabel, 99)

            val post = SocialPost(
                id = "post_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}",
                authorId = me.userId,
                authorName = me.name,
                mediaType = mediaType,
                mediaUri = resolvedRemoteUrl,
                inlineImageBase64 = compactThumbnailBase64,
                caption = caption.trim(),
                shayariTag = shayariTag.trim(),
                timestampMs = System.currentTimeMillis(),
                reachCount = 1
            )
            dao.upsertSocialPost(SocialPostEntity.fromDomain(post))

            val postJson = JSONObject().apply {
                put("id", post.id)
                put("author_id", post.authorId)
                put("authorId", post.authorId)
                put("author_name", post.authorName)
                put("authorName", post.authorName)
                put("media_type", post.mediaType.name)
                put("mediaType", post.mediaType.name)
                if (post.mediaUri.isNotBlank()) {
                    put("media_uri", post.mediaUri)
                    put("mediaUrl", post.mediaUri)
                }
                if (post.inlineImageBase64.isNotBlank()) put("b64", post.inlineImageBase64)
                put("caption", post.caption)
                if (post.shayariTag.isNotBlank()) put("shayari_tag", post.shayariTag)
                put("timestamp_ms", post.timestampMs)
            }.toString()

            var syncedToPostsApi = false
            var syncedToSupabase = false
            val wire = BackendJsonParser.encodePost(post)

            val (postResp, supaOk, sendResult) = coroutineScope {
                val pDef = async {
                    runCatching {
                        val r = api.createPost(postJson.toRequestBody(jsonMediaType))
                        r.isSuccessful
                    }.getOrDefault(false)
                }
                val sDef = async {
                    if (supabaseClient.isConfigured()) supabaseClient.upsertSocialPost(post) else false
                }
                val wDef = async {
                    sendSocialWireEnvelope(
                        sender = me.userId,
                        receiver = BROADCAST_TARGET_ID,
                        wireText = wire,
                        mediaUrl = resolvedRemoteUrl.takeIf { it.isNotBlank() }
                    )
                }
                Triple(pDef.await(), sDef.await(), wDef.await())
            }
            syncedToPostsApi = postResp
            syncedToSupabase = supaOk

            _uploadProgress.value = UploadProgressState("Done", 100)
            val anySucceeded = sendResult is NetworkResult.Success || syncedToPostsApi || syncedToSupabase
            notificationHelper.completeUploadNotification(uploadId, uploadLabel, success = anySucceeded)
            scope.launch { refreshFeed() }

            return when {
                sendResult is NetworkResult.Blocked -> sendResult
                anySucceeded -> NetworkResult.Success(post)
                sendResult is NetworkResult.Error -> NetworkResult.Error(sendResult.message)
                else -> NetworkResult.Success(post)
            }
        } finally {
            _uploadProgress.value = null
        }
    }

    suspend fun toggleLikePost(postId: String) {
        val me = _session.value ?: return
        val existing = dao.getPostById(postId)?.toDomain() ?: return
        val nowLiked = !existing.isLikedByMe
        val updated = existing.copy(
            isLikedByMe = nowLiked,
            likeCount = (existing.likeCount + if (nowLiked) 1 else -1).coerceAtLeast(0),
            reachCount = existing.reachCount + if (nowLiked) 1 else 0
        )
        dao.upsertSocialPost(SocialPostEntity.fromDomain(updated))

        val action = SocialActionEnvelope(
            actionId = "act_${UUID.randomUUID()}",
            actionType = if (nowLiked) "like" else "unlike",
            actorId = me.userId,
            actorName = me.name,
            targetUserId = existing.authorId,
            postId = postId
        )
        recordActionId(action.actionId)
        scope.launch {
            if (supabaseClient.isConfigured()) {
                if (nowLiked) {
                    supabaseClient.upsertPostLike(postId, me.userId)
                } else {
                    supabaseClient.deletePostLike(postId, me.userId)
                }
                supabaseClient.updatePostEngagement(
                    postId = postId,
                    likes = updated.likeCount,
                    comments = updated.commentCount,
                    shares = updated.shareCount
                )
            }
        }
        sendSocialWireEnvelope(me.userId, BROADCAST_TARGET_ID, BackendJsonParser.encodeSocialAction(action))
    }

    suspend fun toggleBookmarkPost(postId: String) {
        val existing = dao.getPostById(postId)?.toDomain() ?: return
        val updated = existing.copy(isBookmarkedByMe = !existing.isBookmarkedByMe)
        dao.upsertSocialPost(SocialPostEntity.fromDomain(updated))
    }

    suspend fun addComment(postId: String, text: String) {
        val me = _session.value ?: return
        val clean = text.trim()
        if (clean.isEmpty()) return
        val now = System.currentTimeMillis()
        val commentId = "cmt_${now}_${UUID.randomUUID().toString().take(6)}"
        val comment = SocialComment(
            id = commentId,
            postId = postId,
            authorId = me.userId,
            authorName = me.name,
            text = clean,
            timestampMs = now
        )
        dao.insertComment(SocialCommentEntity.fromDomain(comment))

        val existing = dao.getPostById(postId)?.toDomain()
        if (existing != null) {
            dao.upsertSocialPost(
                SocialPostEntity.fromDomain(
                    existing.copy(
                        commentCount = existing.commentCount + 1,
                        reachCount = existing.reachCount + 2
                    )
                )
            )
        }

        val action = SocialActionEnvelope(
            actionId = commentId,
            actionType = "comment",
            actorId = me.userId,
            actorName = me.name,
            targetUserId = existing?.authorId.orEmpty(),
            postId = postId,
            payloadText = clean,
            timestampMs = now
        )
        recordActionId(action.actionId)
        scope.launch {
            if (supabaseClient.isConfigured()) {
                supabaseClient.upsertPostComment(comment)
                if (existing != null) {
                    supabaseClient.updatePostEngagement(
                        postId = postId,
                        likes = existing.likeCount,
                        comments = existing.commentCount + 1,
                        shares = existing.shareCount
                    )
                }
            }
        }
        sendSocialWireEnvelope(me.userId, BROADCAST_TARGET_ID, BackendJsonParser.encodeSocialAction(action))
    }

    suspend fun repostPost(postId: String) {
        val me = _session.value ?: return
        val original = dao.getPostById(postId)?.toDomain() ?: return
        val now = System.currentTimeMillis()
        dao.upsertSocialPost(
            SocialPostEntity.fromDomain(
                original.copy(
                    shareCount = original.shareCount + 1,
                    reachCount = original.reachCount + 3
                )
            )
        )
        val repost = original.copy(
            id = "repost_${now}_${UUID.randomUUID().toString().take(6)}",
            authorId = me.userId,
            authorName = me.name,
            timestampMs = now,
            likeCount = 0,
            commentCount = 0,
            shareCount = 0,
            reachCount = 1,
            isLikedByMe = false,
            isBookmarkedByMe = false,
            isRepost = true,
            repostedFromName = original.authorName
        )
        dao.upsertSocialPost(SocialPostEntity.fromDomain(repost))
        scope.launch {
            if (supabaseClient.isConfigured()) {
                supabaseClient.upsertSocialPost(repost)
                supabaseClient.updatePostEngagement(
                    postId = original.id,
                    likes = original.likeCount,
                    comments = original.commentCount,
                    shares = original.shareCount + 1
                )
            }
        }
        sendSocialWireEnvelope(
            me.userId,
            BROADCAST_TARGET_ID,
            BackendJsonParser.encodePost(repost),
            repost.mediaUri.takeIf { it.startsWith("http", true) }
        )
        val repostAction = SocialActionEnvelope(
            actionId = "rep_${repost.id}",
            actionType = "repost",
            actorId = me.userId,
            actorName = me.name,
            targetUserId = original.authorId,
            postId = original.id,
            payloadText = original.caption.take(48),
            timestampMs = now
        )
        recordActionId(repostAction.actionId)
        sendSocialWireEnvelope(me.userId, BROADCAST_TARGET_ID, BackendJsonParser.encodeSocialAction(repostAction))
    }

    suspend fun toggleFollowUser(targetUserId: String) {
        val me = _session.value ?: return
        val cleanMeId = normalizeId(me.userId)
        val cleanTargetInput = normalizeId(targetUserId)
        if (cleanTargetInput.isBlank() || cleanTargetInput.equals(cleanMeId, ignoreCase = true)) return

        val canonicalTargetId = dao.getUserById(cleanTargetInput)?.userId?.let { normalizeId(it) }
            ?.takeIf { it.isNotBlank() } ?: cleanTargetInput
        val targetExtra = dao.getProfileExtra(canonicalTargetId)?.toDomain()
            ?: UserProfileExtras(userId = canonicalTargetId)
        val myExtra = dao.getProfileExtra(cleanMeId)?.toDomain()
            ?: UserProfileExtras(userId = cleanMeId)

        val nowFollowing = !targetExtra.isFollowedByMe
        val delta = if (nowFollowing) 1 else -1

        val nowMs = System.currentTimeMillis()
        val mutationKey = "${cleanMeId.lowercase(Locale.US)}|${canonicalTargetId.lowercase(Locale.US)}"
        pendingFollowMutations[mutationKey] = nowFollowing to nowMs

        if (nowFollowing) {
            dao.upsertSocialRelation(
                SocialRelationEntity(
                    followerId = cleanMeId,
                    followingId = canonicalTargetId,
                    timestampMs = nowMs
                )
            )
        } else {
            dao.deleteSocialRelation(followerId = cleanMeId, followingId = canonicalTargetId)
        }

        val updatedTargetExtra = targetExtra.copy(
            isFollowedByMe = nowFollowing,
            followersCount = (targetExtra.followersCount + delta).coerceAtLeast(0)
        )
        val updatedMyExtra = myExtra.copy(
            followingCount = (myExtra.followingCount + delta).coerceAtLeast(0)
        )
        dao.upsertProfileExtra(ProfileExtraEntity.fromDomain(updatedTargetExtra))
        dao.upsertProfileExtra(ProfileExtraEntity.fromDomain(updatedMyExtra))
        recalculateFollowExtras(cleanMeId, allowDecrease = true)

        val action = SocialActionEnvelope(
            actionId = "act_${UUID.randomUUID()}",
            actionType = if (nowFollowing) "follow" else "unfollow",
            actorId = cleanMeId,
            actorName = me.name,
            targetUserId = canonicalTargetId
        )
        recordActionId(action.actionId)
        scope.launch {
            runCatching {
                val json = JSONObject().apply {
                    put("follower_id", cleanMeId)
                    put("following_id", canonicalTargetId)
                    put("action", if (nowFollowing) "follow" else "unfollow")
                }.toString()
                api.followAction(json.toRequestBody(jsonMediaType))
            }
            if (supabaseClient.isConfigured()) {
                if (nowFollowing) {
                    supabaseClient.upsertFollow(cleanMeId, canonicalTargetId, nowMs)
                } else {
                    supabaseClient.deleteFollow(cleanMeId, canonicalTargetId)
                }
                val refreshedTarget = dao.getProfileExtra(canonicalTargetId)?.toDomain() ?: updatedTargetExtra
                val refreshedMe = dao.getProfileExtra(cleanMeId)?.toDomain() ?: updatedMyExtra
                supabaseClient.updateUserFollowCounts(
                    canonicalTargetId,
                    refreshedTarget.followersCount,
                    refreshedTarget.followingCount
                )
                supabaseClient.updateUserFollowCounts(
                    cleanMeId,
                    refreshedMe.followersCount,
                    refreshedMe.followingCount
                )
            }
        }
        sendSocialWireEnvelope(cleanMeId, BROADCAST_TARGET_ID, BackendJsonParser.encodeSocialAction(action))
    }

    suspend fun removeFollower(followerUserId: String) {
        val me = _session.value ?: return
        val cleanMeId = normalizeId(me.userId)
        val cleanFollowerInput = normalizeId(followerUserId)
        if (cleanFollowerInput.isBlank() || cleanFollowerInput.equals(cleanMeId, ignoreCase = true)) return

        val canonicalFollowerId = dao.getUserById(cleanFollowerInput)?.userId?.let { normalizeId(it) }
            ?.takeIf { it.isNotBlank() } ?: cleanFollowerInput
        val mutationKey = "${canonicalFollowerId.lowercase(Locale.US)}|${cleanMeId.lowercase(Locale.US)}"
        pendingFollowMutations[mutationKey] = false to System.currentTimeMillis()

        dao.deleteSocialRelation(followerId = canonicalFollowerId, followingId = cleanMeId)
        val myExtra = dao.getProfileExtra(cleanMeId)?.toDomain() ?: UserProfileExtras(userId = cleanMeId)
        val updatedMyExtra = myExtra.copy(followersCount = (myExtra.followersCount - 1).coerceAtLeast(0))
        dao.upsertProfileExtra(ProfileExtraEntity.fromDomain(updatedMyExtra))

        val followerExtra = dao.getProfileExtra(canonicalFollowerId)?.toDomain()
            ?: UserProfileExtras(userId = canonicalFollowerId)
        val updatedFollowerExtra = followerExtra.copy(followingCount = (followerExtra.followingCount - 1).coerceAtLeast(0))
        dao.upsertProfileExtra(ProfileExtraEntity.fromDomain(updatedFollowerExtra))
        recalculateFollowExtras(cleanMeId, allowDecrease = true)

        val action = SocialActionEnvelope(
            actionId = "rmf_${UUID.randomUUID()}",
            actionType = "remove_follower",
            actorId = cleanMeId,
            actorName = me.name,
            targetUserId = canonicalFollowerId
        )
        recordActionId(action.actionId)
        scope.launch {
            if (supabaseClient.isConfigured()) {
                supabaseClient.deleteFollow(followerId = canonicalFollowerId, followingId = cleanMeId)
                val refreshedMe = dao.getProfileExtra(cleanMeId)?.toDomain() ?: updatedMyExtra
                val refreshedFollower = dao.getProfileExtra(canonicalFollowerId)?.toDomain() ?: updatedFollowerExtra
                supabaseClient.updateUserFollowCounts(cleanMeId, refreshedMe.followersCount, refreshedMe.followingCount)
                supabaseClient.updateUserFollowCounts(canonicalFollowerId, refreshedFollower.followersCount, refreshedFollower.followingCount)
            }
        }
        sendSocialWireEnvelope(cleanMeId, BROADCAST_TARGET_ID, BackendJsonParser.encodeSocialAction(action))
    }

    suspend fun blockUser(targetUserId: String, targetName: String) {
        val me = _session.value ?: return
        val cleanId = targetUserId.trim()
        if (cleanId.isEmpty() || cleanId.equals(me.userId, ignoreCase = true)) return

        dao.upsertBlockedUser(
            BlockedUserEntity(
                blockedUserId = cleanId,
                blockedName = targetName.ifBlank { cleanId },
                timestampMs = System.currentTimeMillis()
            )
        )
        // Clean up follow relationship locally if either side was following
        val existingTargetExtra = dao.getProfileExtra(cleanId)?.toDomain()
        if (existingTargetExtra?.isFollowedByMe == true) {
            dao.upsertProfileExtra(
                ProfileExtraEntity.fromDomain(
                    existingTargetExtra.copy(
                        isFollowedByMe = false,
                        followersCount = (existingTargetExtra.followersCount - 1).coerceAtLeast(0)
                    )
                )
            )
            val myExtra = dao.getProfileExtra(me.userId)?.toDomain()
            if (myExtra != null) {
                dao.upsertProfileExtra(
                    ProfileExtraEntity.fromDomain(
                        myExtra.copy(followingCount = (myExtra.followingCount - 1).coerceAtLeast(0))
                    )
                )
            }
        }
        dao.deleteSocialRelation(followerId = me.userId, followingId = cleanId)
        dao.deleteSocialRelation(followerId = cleanId, followingId = me.userId)
        recalculateFollowExtras(me.userId)

        scope.launch {
            runCatching {
                val json = JSONObject().apply {
                    put("user_id", me.userId)
                    put("target_user_id", cleanId)
                    put("blocked_user_id", cleanId)
                }.toString()
                api.blockUser(json.toRequestBody(jsonMediaType))
            }
            if (supabaseClient.isConfigured()) {
                supabaseClient.upsertBlock(me.userId, cleanId, targetName)
                supabaseClient.deleteFollow(me.userId, cleanId)
                supabaseClient.deleteFollow(cleanId, me.userId)
            }
        }
    }

    suspend fun unblockUser(targetUserId: String) {
        val me = _session.value ?: return
        val cleanId = targetUserId.trim()
        if (cleanId.isEmpty()) return

        dao.deleteBlockedUser(cleanId)
        scope.launch {
            runCatching {
                val json = JSONObject().apply {
                    put("user_id", me.userId)
                    put("target_user_id", cleanId)
                    put("blocked_user_id", cleanId)
                }.toString()
                api.unblockUser(json.toRequestBody(jsonMediaType))
            }
            if (supabaseClient.isConfigured()) {
                supabaseClient.deleteBlock(me.userId, cleanId)
            }
        }
    }

    suspend fun updateMyBio(newBio: String): NetworkResult<Unit> {
        return updateMyProfile(newBio = newBio, avatarUri = null)
    }

    suspend fun updateMyAvatar(avatarUri: Uri): NetworkResult<Unit> {
        return updateMyProfile(newBio = null, avatarUri = avatarUri)
    }

    suspend fun updateMyProfile(newBio: String?, avatarUri: Uri?): NetworkResult<Unit> {
        val me = _session.value ?: return NetworkResult.Error("Not logged in.")
        val cleanBio = newBio?.trim()

        var uploadedAvatarUrl: String? = null
        if (avatarUri != null) {
            val inspected = MediaHelper.inspectPickedUri(appContext, avatarUri, MessageKind.IMAGE)
            val uploaded = mediaUploadService.uploadUri(
                uri = avatarUri,
                fileName = inspected.displayName.ifBlank { "avatar_${me.userId}.jpg" },
                mimeType = inspected.mimeType,
                userId = me.userId,
                mediaTypeTag = "avatar"
            )
            if (uploaded == null || uploaded.remoteUrl.isBlank()) {
                return NetworkResult.Error("Profile photo upload failed. Check internet and try again.")
            }
            uploadedAvatarUrl = uploaded.remoteUrl
        }

        val existingExtra = dao.getProfileExtra(me.userId)?.toDomain()
            ?: UserProfileExtras(userId = me.userId)
        val effectiveBio = cleanBio ?: existingExtra.bio

        if (cleanBio != null) {
            dao.upsertProfileExtra(
                ProfileExtraEntity.fromDomain(existingExtra.copy(bio = cleanBio))
            )
        }

        val existingUser = dao.getUserById(me.userId)?.toDomain()
            ?: ChatUser(userId = me.userId, name = me.name, phone = me.phone.takeIf { it.isNotBlank() })
        val effectiveAvatar = uploadedAvatarUrl ?: existingUser.avatarUrl.orEmpty()
        dao.upsertUser(
            UserEntity.fromDomain(
                existingUser.copy(
                    avatarUrl = effectiveAvatar.takeIf { it.isNotBlank() },
                    bio = effectiveBio
                )
            )
        )

        val profileJson = JSONObject().apply {
            put("user_id", me.userId)
            put("userId", me.userId)
            put("username", me.userId)
            put("name", me.name)
            put("bio", effectiveBio)
            if (effectiveAvatar.isNotBlank()) {
                put("avatar_url", effectiveAvatar)
                put("avatarUrl", effectiveAvatar)
            }
            if (me.phone.isNotBlank()) put("phone", me.phone)
        }.toString()

        runCatching {
            val putResp = api.updateProfile(profileJson.toRequestBody(jsonMediaType))
            if (!putResp.isSuccessful) {
                api.createOrUpdateProfile(profileJson.toRequestBody(jsonMediaType))
            }
        }
        scope.launch {
            supabaseClient.upsertUserProfile(
                userId = me.userId,
                name = me.name,
                phone = me.phone,
                deviceId = me.deviceLockId,
                bio = effectiveBio,
                avatarUrl = effectiveAvatar
            )
        }

        if (cleanBio != null) {
            val bioAction = SocialActionEnvelope(
                actionId = "bio_${UUID.randomUUID()}",
                actionType = "profile_bio",
                actorId = me.userId,
                actorName = me.name,
                targetUserId = me.userId,
                payloadText = cleanBio
            )
            recordActionId(bioAction.actionId)
            sendSocialWireEnvelope(me.userId, BROADCAST_TARGET_ID, BackendJsonParser.encodeSocialAction(bioAction))
        }
        if (uploadedAvatarUrl != null) {
            val avatarAction = SocialActionEnvelope(
                actionId = "avt_${UUID.randomUUID()}",
                actionType = "profile_avatar",
                actorId = me.userId,
                actorName = me.name,
                targetUserId = me.userId,
                payloadText = uploadedAvatarUrl
            )
            recordActionId(avatarAction.actionId)
            sendSocialWireEnvelope(me.userId, BROADCAST_TARGET_ID, BackendJsonParser.encodeSocialAction(avatarAction))
        }
        return NetworkResult.Success(Unit)
    }

    suspend fun markAllActivityRead() {
        dao.markAllActivityRead()
    }

    private suspend fun sendSocialWireEnvelope(
        sender: String,
        receiver: String,
        wireText: String,
        mediaUrl: String? = null
    ): NetworkResult<Unit> {
        val json = JSONObject().apply {
            put("sender_id", sender)
            put("senderId", sender)
            put("sender", sender)
            put("receiver_id", receiver)
            put("receiverId", receiver)
            put("receiver", receiver)
            put("message", wireText)
            put("text", wireText)
            put("content", wireText)
            if (!mediaUrl.isNullOrBlank() && mediaUrl.startsWith("http", ignoreCase = true)) {
                put("media_url", mediaUrl)
                put("mediaUrl", mediaUrl)
            }
            put("msg_type", "text")
            put("type", "text")
            put("timestamp", System.currentTimeMillis())
        }.toString()
        return try {
            val resp = api.sendMessage(json.toRequestBody(jsonMediaType))
            when {
                resp.code() == 403 -> {
                    _blockedEvents.tryEmit(BLOCKED_MESSAGE)
                    NetworkResult.Blocked(BLOCKED_MESSAGE)
                }
                resp.isSuccessful -> NetworkResult.Success(Unit)
                else -> NetworkResult.Error("Server sync failed (${resp.code()}).")
            }
        } catch (e: IOException) {
            NetworkResult.Error("Saved locally; server unreachable right now.")
        } catch (e: Exception) {
            NetworkResult.Error(e.localizedMessage ?: "Failed to sync with server.")
        }
    }

    private suspend fun applyIncomingSocialActions(actions: List<SocialActionEnvelope>) {
        val me = _session.value ?: return
        val blockedIds = dao.getBlockedUserIds().map { it.lowercase(Locale.US) }.toSet()
        for (action in actions) {
            if (!processedSocialActionIds.add(action.actionId)) continue
            val inserted = dao.markSocialActionApplied(AppliedSocialActionEntity(action.actionId))
            if (inserted == -1L) continue

            val isMine = action.actorId.equals(me.userId, ignoreCase = true)
            val isActorBlocked = action.actorId.lowercase(Locale.US) in blockedIds

            when (action.actionType) {
                "like", "unlike" -> {
                    val post = dao.getPostById(action.postId)?.toDomain() ?: continue
                    val isLike = action.actionType == "like"
                    val delta = if (isLike) 1 else -1
                    dao.upsertSocialPost(
                        SocialPostEntity.fromDomain(
                            post.copy(
                                likeCount = (post.likeCount + delta).coerceAtLeast(0),
                                reachCount = post.reachCount + if (delta > 0) 1 else 0,
                                isLikedByMe = if (isMine) isLike else post.isLikedByMe
                            )
                        )
                    )
                    if (isLike && !isMine && !isActorBlocked && post.authorId.equals(me.userId, ignoreCase = true)) {
                        emitActivityNotification(
                            ActivityNotification(
                                id = action.actionId,
                                type = ActivityType.LIKE,
                                actorId = action.actorId,
                                actorName = action.actorName,
                                postId = post.id,
                                postSnippet = post.caption.take(48),
                                timestampMs = action.timestampMs
                            )
                        )
                    }
                }

                "comment" -> {
                    val existingComment = dao.getCommentById(action.actionId)
                    dao.insertComment(
                        SocialCommentEntity(
                            id = action.actionId,
                            postId = action.postId,
                            authorId = action.actorId,
                            authorName = action.actorName,
                            text = action.payloadText,
                            timestampMs = action.timestampMs
                        )
                    )
                    val post = dao.getPostById(action.postId)?.toDomain()
                    if (post != null && existingComment == null) {
                        dao.upsertSocialPost(
                            SocialPostEntity.fromDomain(
                                post.copy(
                                    commentCount = post.commentCount + 1,
                                    reachCount = post.reachCount + 2
                                )
                            )
                        )
                        if (!isMine && !isActorBlocked && post.authorId.equals(me.userId, ignoreCase = true)) {
                            emitActivityNotification(
                                ActivityNotification(
                                    id = action.actionId,
                                    type = ActivityType.COMMENT,
                                    actorId = action.actorId,
                                    actorName = action.actorName,
                                    postId = post.id,
                                    postSnippet = action.payloadText.take(60),
                                    timestampMs = action.timestampMs
                                )
                            )
                        }
                    }
                }

                "repost" -> {
                    val post = dao.getPostById(action.postId)?.toDomain() ?: continue
                    dao.upsertSocialPost(
                        SocialPostEntity.fromDomain(
                            post.copy(
                                shareCount = post.shareCount + 1,
                                reachCount = post.reachCount + 3
                            )
                        )
                    )
                    if (!isMine && !isActorBlocked && post.authorId.equals(me.userId, ignoreCase = true)) {
                        emitActivityNotification(
                            ActivityNotification(
                                id = action.actionId,
                                type = ActivityType.REPOST,
                                actorId = action.actorId,
                                actorName = action.actorName,
                                postId = post.id,
                                postSnippet = action.payloadText.take(48),
                                timestampMs = action.timestampMs
                            )
                        )
                    }
                }

                "follow", "unfollow" -> {
                    val isFollow = action.actionType == "follow"
                    val delta = if (isFollow) 1 else -1
                    if (action.actorId.isNotBlank() && action.targetUserId.isNotBlank()) {
                        if (isFollow) {
                            dao.upsertSocialRelation(
                                SocialRelationEntity(
                                    followerId = action.actorId,
                                    followingId = action.targetUserId,
                                    timestampMs = action.timestampMs
                                )
                            )
                        } else {
                            dao.deleteSocialRelation(
                                followerId = action.actorId,
                                followingId = action.targetUserId
                            )
                        }
                    }
                    if (action.targetUserId.isNotBlank()) {
                        val targetExtra = dao.getProfileExtra(action.targetUserId)?.toDomain()
                            ?: UserProfileExtras(userId = action.targetUserId)
                        dao.upsertProfileExtra(
                            ProfileExtraEntity.fromDomain(
                                targetExtra.copy(
                                    followersCount = (targetExtra.followersCount + delta).coerceAtLeast(0),
                                    isFollowedByMe = if (isMine) isFollow else targetExtra.isFollowedByMe
                                )
                            )
                        )
                    }
                    if (action.actorId.isNotBlank()) {
                        val actorExtra = dao.getProfileExtra(action.actorId)?.toDomain()
                            ?: UserProfileExtras(userId = action.actorId)
                        dao.upsertProfileExtra(
                            ProfileExtraEntity.fromDomain(
                                actorExtra.copy(
                                    followingCount = (actorExtra.followingCount + delta).coerceAtLeast(0)
                                )
                            )
                        )
                    }
                    if (isFollow && !isMine && !isActorBlocked &&
                        action.targetUserId.equals(me.userId, ignoreCase = true)
                    ) {
                        emitActivityNotification(
                            ActivityNotification(
                                id = action.actionId,
                                type = ActivityType.FOLLOW,
                                actorId = action.actorId,
                                actorName = action.actorName,
                                postSnippet = "Started following you",
                                timestampMs = action.timestampMs
                            )
                        )
                    }
                }

                "remove_follower" -> {
                    // actorId removed targetUserId from actorId's followers list
                    if (action.actorId.isNotBlank() && action.targetUserId.isNotBlank()) {
                        dao.deleteSocialRelation(
                            followerId = action.targetUserId,
                            followingId = action.actorId
                        )
                        val actorExtra = dao.getProfileExtra(action.actorId)?.toDomain()
                            ?: UserProfileExtras(userId = action.actorId)
                        dao.upsertProfileExtra(
                            ProfileExtraEntity.fromDomain(
                                actorExtra.copy(
                                    followersCount = (actorExtra.followersCount - 1).coerceAtLeast(0)
                                )
                            )
                        )
                        val removedFollowerExtra = dao.getProfileExtra(action.targetUserId)?.toDomain()
                            ?: UserProfileExtras(userId = action.targetUserId)
                        dao.upsertProfileExtra(
                            ProfileExtraEntity.fromDomain(
                                removedFollowerExtra.copy(
                                    followingCount = (removedFollowerExtra.followingCount - 1).coerceAtLeast(0),
                                    isFollowedByMe = if (action.targetUserId.equals(me.userId, true)) {
                                        false
                                    } else {
                                        removedFollowerExtra.isFollowedByMe
                                    }
                                )
                            )
                        )
                    }
                }

                "profile_bio" -> {
                    val extra = dao.getProfileExtra(action.actorId)?.toDomain()
                        ?: UserProfileExtras(userId = action.actorId)
                    dao.upsertProfileExtra(
                        ProfileExtraEntity.fromDomain(extra.copy(bio = action.payloadText))
                    )
                    dao.getUserById(action.actorId)?.let { u ->
                        dao.upsertUser(u.copy(bio = action.payloadText))
                    }
                }

                "profile_avatar" -> {
                    val resolvedUrl = BackendConfig.resolveUploadUrl(action.payloadText)
                    if (resolvedUrl.isNotBlank()) {
                        val existingUser = dao.getUserById(action.actorId)?.toDomain()
                            ?: ChatUser(userId = action.actorId, name = action.actorName)
                        dao.upsertUser(UserEntity.fromDomain(existingUser.copy(avatarUrl = resolvedUrl)))
                    }
                }
            }
        }
    }

    // ==================== Live GPS & Lifecycle ====================

    fun startLiveLocationSharing(receiver: String, durationMinutes: Int = 15) {
        liveLocationJob?.cancel()
        _isLiveLocationSharing.value = true
        val durationMs = durationMinutes * 60_000L
        liveLocationJob = scope.launch {
            try {
                locationTracker.liveLocationStream(durationMs).collect { locPayload ->
                    sendLocationMessage(receiver, locPayload)
                }
            } finally {
                _isLiveLocationSharing.value = false
            }
        }
    }

    fun stopLiveLocationSharing() {
        liveLocationJob?.cancel()
        liveLocationJob = null
        _isLiveLocationSharing.value = false
    }

    suspend fun logoutAndResetDeviceLock() {
        val oldUserId = _session.value?.userId
        if (!oldUserId.isNullOrBlank() && supabaseClient.isConfigured()) {
            runCatching { supabaseClient.updateUserPresence(oldUserId, online = false) }
        }
        stopPolling()
        stopLiveLocationSharing()
        signalingClient.disconnect()
        webRTCClient.cleanupCallResources()
        baselineLoaded = false
        activePeerTarget = null
        seenMessageKeys.clear()
        processedSocialActionIds.clear()
        _syncError.value = null
        dao.clearUsers()
        dao.clearMessages()
        dao.clearThreadReads()
        dao.clearSocialPosts()
        dao.clearSocialComments()
        dao.clearProfileExtras()
        dao.clearActivityNotifications()
        dao.clearAppliedSocialActions()
        dao.clearSocialRelations()
        dao.clearBlockedUsers()
        sessionManager.resetSessionLock()
        _session.value = null
    }

    private suspend fun handleIncomingSignal(envelope: SignalingEnvelope) {
        val currentUser = _session.value ?: return
        if (dao.isUserBlocked(envelope.sender)) return
        if (envelope.type == "read_receipt") {
            dao.updateOutgoingStatus(
                senderId = currentUser.userId,
                receiverId = envelope.sender,
                status = MessageDeliveryStatus.READ.name
            )
            return
        }
        if (envelope.type == "offer" && !envelope.sender.equals(currentUser.userId, ignoreCase = true)) {
            val callKey = "call_${envelope.signalId}"
            if (processedSocialActionIds.add(callKey)) {
                dao.markSocialActionApplied(AppliedSocialActionEntity(callKey))
                val callerName = dao.getUserById(envelope.sender)?.name
                    ?: envelope.senderName?.takeIf { it.isNotBlank() }
                    ?: envelope.sender
                emitActivityNotification(
                    ActivityNotification(
                        id = callKey,
                        type = ActivityType.CALL,
                        actorId = envelope.sender,
                        actorName = callerName,
                        postSnippet = if (envelope.isVideo) "Incoming video call" else "Incoming audio call",
                        timestampMs = envelope.timestampMs
                    )
                )
            }
        }
        webRTCClient.onIncomingSignal(envelope)
    }

    fun startPolling() {
        if (pollingJob?.isActive == true) return
        pollingJob = scope.launch {
            while (isActive && _session.value != null) {
                val result = refreshFeed()
                if (result is NetworkResult.Blocked) {
                    delay(15_000L)
                } else {
                    delay(3_000L)
                }
            }
        }
    }

    fun stopPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }

    private suspend fun processIncomingNotifications(
        users: List<ChatUser>,
        messages: List<ChatMessage>
    ) {
        val currentUser = _session.value ?: return
        if (!baselineLoaded) {
            val existingKeys = messages.map { it.dedupeKey }.toSet()
            seenMessageKeys.addAll(existingKeys)
            sessionManager.addNotifiedMessageIds(existingKeys)
            baselineLoaded = true
            return
        }

        val userLookup = users.associateBy { it.userId }
        val blockedIds = dao.getBlockedUserIds().map { it.lowercase(Locale.US) }.toSet()
        val newlyNotified = mutableSetOf<String>()

        for (msg in messages) {
            val key = msg.dedupeKey
            if (seenMessageKeys.contains(key)) continue
            seenMessageKeys.add(key)
            newlyNotified.add(key)

            val isSenderBlocked = msg.sender.lowercase(Locale.US) in blockedIds
            val isFromSomeoneElse = !msg.sender.equals(currentUser.userId, ignoreCase = true)
            val isAddressedToMe = msg.isBroadcast || msg.receiver.equals(currentUser.userId, ignoreCase = true)
            if (isFromSomeoneElse && isAddressedToMe && !isSenderBlocked) {
                val senderDisplay = msg.senderName
                    ?: userLookup[msg.sender]?.name
                    ?: msg.sender
                notificationHelper.showIncomingMessageNotification(msg, senderDisplay)
            }
        }

        if (newlyNotified.isNotEmpty()) {
            sessionManager.addNotifiedMessageIds(newlyNotified)
        }
    }

    private fun extractErrorMessage(raw: String?, fallback: String): String {
        if (raw.isNullOrBlank()) return fallback
        return runCatching {
            val obj = JSONObject(raw)
            obj.optString("error").takeIf { it.isNotBlank() }
                ?: obj.optString("message").takeIf { it.isNotBlank() }
                ?: obj.optString("detail").takeIf { it.isNotBlank() }
                ?: fallback
        }.getOrDefault(fallback)
    }

    companion object {
        @Volatile
        private var instance: ChatRepository? = null

        fun getInstance(context: Context): ChatRepository {
            return instance ?: synchronized(this) {
                instance ?: ChatRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}
