package com.example.data.network

import android.net.Uri
import com.example.data.model.BlockedUser
import com.example.data.model.ChatUser
import com.example.data.model.SignalingEnvelope
import com.example.data.model.SocialComment
import com.example.data.model.SocialPost
import com.example.data.model.SocialRelation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class SupabasePostLike(
    val postId: String,
    val userId: String,
    val timestampMs: Long
)

/**
 * Full Supabase PostgREST integration targeting:
 * https://odgacsgunlkkvgyqknmm.supabase.co/rest/v1
 * Syncs users, posts/reels, follows, likes, comments, blocks, and WebRTC call_signals
 * across devices in real time alongside Render backend.
 */
class SupabaseRestClient(
    private val httpClient: OkHttpClient = RetrofitClient.externalHttpClient
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    fun isConfigured(): Boolean = BackendConfig.isSupabaseConfigured()

    private fun Request.Builder.withSupabaseHeaders(
        key: String,
        prefer: String? = null
    ): Request.Builder {
        header("apikey", key)
        header("Authorization", "Bearer $key")
        if (prefer != null) {
            header("Content-Type", "application/json")
            header("Prefer", prefer)
        }
        return this
    }

    private fun executeGetWithFallback(key: String, vararg candidateUrls: String): String? {
        for (url in candidateUrls) {
            val req = Request.Builder()
                .url(url)
                .withSupabaseHeaders(key)
                .get()
                .build()
            val body = runCatching {
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string().orEmpty() else null
                }
            }.getOrNull()
            if (body != null) return body
        }
        return null
    }

    private fun executePostWithFallback(
        key: String,
        prefer: String,
        conflictUrl: String,
        plainUrl: String?,
        payloads: List<String>
    ): Boolean {
        for (payload in payloads) {
            val req = Request.Builder()
                .url(conflictUrl)
                .withSupabaseHeaders(key, prefer)
                .post(payload.toRequestBody(jsonMediaType))
                .build()
            val ok = runCatching {
                httpClient.newCall(req).execute().use { it.isSuccessful }
            }.getOrDefault(false)
            if (ok) return true
        }
        if (plainUrl != null) {
            for (payload in payloads) {
                val req = Request.Builder()
                    .url(plainUrl)
                    .withSupabaseHeaders(key, "return=minimal")
                    .post(payload.toRequestBody(jsonMediaType))
                    .build()
                val ok = runCatching {
                    httpClient.newCall(req).execute().use { it.isSuccessful || it.code == 409 }
                }.getOrDefault(false)
                if (ok) return true
            }
        }
        return false
    }

    // ==================== Users (public.users) ====================

    suspend fun upsertUserProfile(
        userId: String,
        name: String,
        phone: String = "",
        deviceId: String = "",
        bio: String = "",
        avatarUrl: String = "",
        online: Boolean = true
    ): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val cleanId = userId.trim().removePrefix("@")
        if (key.isEmpty() || cleanId.isBlank()) return@withContext false

        val now = System.currentTimeMillis()
        val fullPayload = JSONObject().apply {
            put("user_id", cleanId)
            put("name", name.trim().ifBlank { cleanId })
            if (phone.isNotBlank()) put("phone", phone.trim())
            if (deviceId.isNotBlank()) put("device_id", deviceId.trim())
            if (bio.isNotBlank()) put("bio", bio.trim())
            if (avatarUrl.isNotBlank()) put("avatar_url", avatarUrl.trim())
            put("online", online)
            put("status", if (online) "online" else "offline")
            put("last_seen", now)
        }.toString()
        val minimalPayload = JSONObject().apply {
            put("user_id", cleanId)
            put("name", name.trim().ifBlank { cleanId })
            if (bio.isNotBlank()) put("bio", bio.trim())
            if (avatarUrl.isNotBlank()) put("avatar_url", avatarUrl.trim())
            put("online", online)
            put("last_seen", now)
        }.toString()

        executePostWithFallback(
            key = key,
            prefer = "resolution=merge-duplicates,return=minimal",
            conflictUrl = "${BackendConfig.SUPABASE_REST_URL}users?on_conflict=user_id",
            plainUrl = "${BackendConfig.SUPABASE_REST_URL}users",
            payloads = listOf(fullPayload, minimalPayload)
        )
    }

    suspend fun updateUserPresence(userId: String, online: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val cleanId = userId.trim().removePrefix("@")
        if (key.isEmpty() || cleanId.isEmpty()) return@withContext false

        val payload = JSONObject().apply {
            put("online", online)
            put("status", if (online) "online" else "offline")
            put("last_seen", System.currentTimeMillis())
        }.toString()

        val encodedId = Uri.encode(cleanId)
        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}users?user_id=ilike.$encodedId")
            .withSupabaseHeaders(key, "return=minimal")
            .patch(payload.toRequestBody(jsonMediaType))
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun updateUserFollowCounts(
        userId: String,
        followersCount: Int,
        followingCount: Int
    ): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val cleanId = userId.trim().removePrefix("@")
        if (key.isEmpty() || cleanId.isEmpty()) return@withContext false

        val payload = JSONObject().apply {
            put("followers_count", followersCount.coerceAtLeast(0))
            put("following_count", followingCount.coerceAtLeast(0))
        }.toString()

        val encodedId = Uri.encode(cleanId)
        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}users?user_id=ilike.$encodedId")
            .withSupabaseHeaders(key, "return=minimal")
            .patch(payload.toRequestBody(jsonMediaType))
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun fetchUsersRaw(): String? = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty()) return@withContext null

        executeGetWithFallback(
            key,
            "${BackendConfig.SUPABASE_REST_URL}users?select=*&order=last_seen.desc&limit=500",
            "${BackendConfig.SUPABASE_REST_URL}users?select=*&limit=500"
        )
    }

    suspend fun fetchUsers(): List<ChatUser> {
        val raw = fetchUsersRaw() ?: return emptyList()
        return parseSupabaseUsers(raw)
    }

    suspend fun fetchUserById(userId: String): List<ChatUser> = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val clean = userId.trim().removePrefix("@")
        if (key.isEmpty() || clean.isEmpty()) return@withContext emptyList()

        val encoded = Uri.encode(clean)
        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}users?select=*&user_id=ilike.$encoded&limit=5")
            .withSupabaseHeaders(key)
            .get()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                parseSupabaseUsers(resp.body?.string().orEmpty())
            }
        }.getOrDefault(emptyList())
    }

    suspend fun searchUsers(query: String): List<ChatUser> = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val clean = query.trim().removePrefix("@")
        if (key.isEmpty() || clean.isEmpty()) return@withContext emptyList()

        val encoded = Uri.encode("*$clean*")
        val url = "${BackendConfig.SUPABASE_REST_URL}users?select=*&or=(user_id.ilike.$encoded,name.ilike.$encoded,phone.ilike.$encoded)&limit=50"
        val req = Request.Builder()
            .url(url)
            .withSupabaseHeaders(key)
            .get()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                parseSupabaseUsers(resp.body?.string().orEmpty())
            }
        }.getOrDefault(emptyList())
    }

    // ==================== Posts & Reels (public.posts) ====================

    suspend fun upsertSocialPost(post: SocialPost): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty()) return@withContext false

        val cleanAuthorId = post.authorId.trim().removePrefix("@")
        val compactB64 = if (post.mediaUri.startsWith("http", ignoreCase = true) && post.inlineImageBase64.length > 16_000) {
            ""
        } else {
            post.inlineImageBase64
        }
        val fullPayload = JSONObject().apply {
            put("id", post.id)
            put("author_id", cleanAuthorId)
            put("author_name", post.authorName)
            put("media_type", post.mediaType.name)
            put("media_uri", post.mediaUri)
            put("b64", compactB64)
            put("caption", post.caption)
            put("shayari_tag", post.shayariTag)
            put("timestamp_ms", post.timestampMs)
            put("is_repost", post.isRepost)
            post.repostedFromName?.let { put("repost_from", it) }
        }.toString()

        val corePayload = JSONObject().apply {
            put("id", post.id)
            put("author_id", cleanAuthorId)
            put("author_name", post.authorName)
            put("media_type", post.mediaType.name)
            put("media_uri", post.mediaUri)
            put("caption", post.caption)
            put("timestamp_ms", post.timestampMs)
        }.toString()

        val mediaUrlPayload = JSONObject().apply {
            put("id", post.id)
            put("author_id", cleanAuthorId)
            put("author_name", post.authorName)
            put("media_type", post.mediaType.name)
            put("media_url", post.mediaUri)
            put("caption", post.caption)
            put("timestamp_ms", post.timestampMs)
        }.toString()

        val minimalPayload = JSONObject().apply {
            put("id", post.id)
            put("author_id", cleanAuthorId)
            put("author_name", post.authorName)
            put("media_type", post.mediaType.name)
            put("media_uri", post.mediaUri)
            put("caption", post.caption)
        }.toString()

        executePostWithFallback(
            key = key,
            prefer = "resolution=merge-duplicates,return=minimal",
            conflictUrl = "${BackendConfig.SUPABASE_REST_URL}posts?on_conflict=id",
            plainUrl = "${BackendConfig.SUPABASE_REST_URL}posts",
            payloads = listOf(fullPayload, corePayload, mediaUrlPayload, minimalPayload)
        )
    }

    suspend fun updatePostEngagement(
        postId: String,
        likes: Int,
        comments: Int,
        shares: Int
    ): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty() || postId.isBlank()) return@withContext false

        val payload = JSONObject().apply {
            put("likes", likes.coerceAtLeast(0))
            put("comments", comments.coerceAtLeast(0))
            put("shares", shares.coerceAtLeast(0))
        }.toString()

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}posts?id=eq.${Uri.encode(postId)}")
            .withSupabaseHeaders(key, "return=minimal")
            .patch(payload.toRequestBody(jsonMediaType))
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun fetchSocialPostsRaw(): String? = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty()) return@withContext null

        executeGetWithFallback(
            key,
            "${BackendConfig.SUPABASE_REST_URL}posts?select=*&order=timestamp_ms.desc&limit=200",
            "${BackendConfig.SUPABASE_REST_URL}posts?select=*&order=created_at.desc&limit=200",
            "${BackendConfig.SUPABASE_REST_URL}posts?select=*&limit=200"
        )
    }

    suspend fun fetchSocialPosts(): List<SocialPost> {
        val raw = fetchSocialPostsRaw() ?: return emptyList()
        return BackendJsonParser.parseSocialPosts(raw)
    }

    suspend fun fetchSocialPostsByAuthor(authorId: String): List<SocialPost> = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val cleanId = authorId.trim().removePrefix("@")
        if (key.isEmpty() || cleanId.isEmpty()) return@withContext emptyList()

        val encoded = Uri.encode(cleanId)
        val raw = executeGetWithFallback(
            key,
            "${BackendConfig.SUPABASE_REST_URL}posts?select=*&author_id=ilike.$encoded&order=timestamp_ms.desc&limit=80",
            "${BackendConfig.SUPABASE_REST_URL}posts?select=*&author_id=ilike.$encoded&limit=80",
            "${BackendConfig.SUPABASE_REST_URL}posts?select=*&user_id=ilike.$encoded&limit=80"
        ) ?: return@withContext emptyList()

        BackendJsonParser.parseSocialPosts(raw)
    }

    // ==================== Follows (public.follows) ====================

    suspend fun upsertFollow(
        followerId: String,
        followingId: String,
        timestampMs: Long = System.currentTimeMillis()
    ): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val cleanFollower = followerId.trim().removePrefix("@")
        val cleanFollowing = followingId.trim().removePrefix("@")
        if (key.isEmpty() || cleanFollower.isBlank() || cleanFollowing.isBlank()) return@withContext false

        val fullPayload = JSONObject().apply {
            put("follower_id", cleanFollower)
            put("following_id", cleanFollowing)
            put("timestamp_ms", timestampMs)
        }.toString()

        val corePayload = JSONObject().apply {
            put("follower_id", cleanFollower)
            put("following_id", cleanFollowing)
        }.toString()

        executePostWithFallback(
            key = key,
            prefer = "resolution=merge-duplicates,return=minimal",
            conflictUrl = "${BackendConfig.SUPABASE_REST_URL}follows?on_conflict=follower_id,following_id",
            plainUrl = "${BackendConfig.SUPABASE_REST_URL}follows",
            payloads = listOf(fullPayload, corePayload)
        )
    }

    suspend fun deleteFollow(followerId: String, followingId: String): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val cleanFollower = followerId.trim().removePrefix("@")
        val cleanFollowing = followingId.trim().removePrefix("@")
        if (key.isEmpty() || cleanFollower.isBlank() || cleanFollowing.isBlank()) return@withContext false

        val f1 = Uri.encode(cleanFollower)
        val f2 = Uri.encode(cleanFollowing)
        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}follows?follower_id=ilike.$f1&following_id=ilike.$f2")
            .withSupabaseHeaders(key, "return=minimal")
            .delete()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun fetchAllFollows(): List<SocialRelation>? = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty()) return@withContext null

        val raw = executeGetWithFallback(
            key,
            "${BackendConfig.SUPABASE_REST_URL}follows?select=*&order=timestamp_ms.desc&limit=1000",
            "${BackendConfig.SUPABASE_REST_URL}follows?select=*&order=created_at.desc&limit=1000",
            "${BackendConfig.SUPABASE_REST_URL}follows?select=*&limit=1000"
        ) ?: return@withContext null

        parseSupabaseFollows(raw)
    }

    suspend fun fetchFollowsForUser(userId: String): List<SocialRelation> = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val cleanId = userId.trim().removePrefix("@")
        if (key.isEmpty() || cleanId.isEmpty()) return@withContext emptyList()

        val enc = Uri.encode(cleanId)
        val raw = executeGetWithFallback(
            key,
            "${BackendConfig.SUPABASE_REST_URL}follows?select=*&or=(follower_id.ilike.$enc,following_id.ilike.$enc)&order=timestamp_ms.desc&limit=500",
            "${BackendConfig.SUPABASE_REST_URL}follows?select=*&or=(follower_id.ilike.$enc,following_id.ilike.$enc)&limit=500"
        ) ?: return@withContext emptyList()

        parseSupabaseFollows(raw)
    }

    // ==================== Likes & Comments (public.post_likes, public.post_comments) ====================

    suspend fun upsertPostLike(postId: String, userId: String): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val cleanUser = userId.trim().removePrefix("@")
        if (key.isEmpty() || postId.isBlank() || cleanUser.isBlank()) return@withContext false

        val payload = JSONObject().apply {
            put("post_id", postId.trim())
            put("user_id", cleanUser)
        }.toString()

        executePostWithFallback(
            key = key,
            prefer = "resolution=merge-duplicates,return=minimal",
            conflictUrl = "${BackendConfig.SUPABASE_REST_URL}post_likes?on_conflict=post_id,user_id",
            plainUrl = "${BackendConfig.SUPABASE_REST_URL}post_likes",
            payloads = listOf(payload)
        )
    }

    suspend fun deletePostLike(postId: String, userId: String): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val cleanUser = userId.trim().removePrefix("@")
        if (key.isEmpty() || postId.isBlank() || cleanUser.isBlank()) return@withContext false

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}post_likes?post_id=eq.${Uri.encode(postId)}&user_id=ilike.${Uri.encode(cleanUser)}")
            .withSupabaseHeaders(key, "return=minimal")
            .delete()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun fetchRecentPostLikes(): List<SupabasePostLike> = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty()) return@withContext emptyList()

        val raw = executeGetWithFallback(
            key,
            "${BackendConfig.SUPABASE_REST_URL}post_likes?select=post_id,user_id,created_at&order=created_at.desc&limit=300",
            "${BackendConfig.SUPABASE_REST_URL}post_likes?select=*&limit=300"
        ) ?: return@withContext emptyList()

        parseSupabasePostLikes(raw)
    }

    suspend fun upsertPostComment(comment: SocialComment): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty() || comment.postId.isBlank()) return@withContext false

        val fullPayload = JSONObject().apply {
            put("id", comment.id)
            put("post_id", comment.postId)
            put("author_id", comment.authorId.trim().removePrefix("@"))
            put("author_name", comment.authorName)
            put("text", comment.text)
            put("timestamp_ms", comment.timestampMs)
        }.toString()
        val corePayload = JSONObject().apply {
            put("id", comment.id)
            put("post_id", comment.postId)
            put("author_id", comment.authorId.trim().removePrefix("@"))
            put("author_name", comment.authorName)
            put("text", comment.text)
        }.toString()

        executePostWithFallback(
            key = key,
            prefer = "resolution=merge-duplicates,return=minimal",
            conflictUrl = "${BackendConfig.SUPABASE_REST_URL}post_comments?on_conflict=id",
            plainUrl = "${BackendConfig.SUPABASE_REST_URL}post_comments",
            payloads = listOf(fullPayload, corePayload)
        )
    }

    suspend fun fetchRecentPostComments(): List<SocialComment> = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty()) return@withContext emptyList()

        val raw = executeGetWithFallback(
            key,
            "${BackendConfig.SUPABASE_REST_URL}post_comments?select=*&order=timestamp_ms.desc&limit=300",
            "${BackendConfig.SUPABASE_REST_URL}post_comments?select=*&order=created_at.desc&limit=300",
            "${BackendConfig.SUPABASE_REST_URL}post_comments?select=*&limit=300"
        ) ?: return@withContext emptyList()

        parseSupabasePostComments(raw)
    }

    // ==================== Blocks (public.blocks) ====================

    suspend fun upsertBlock(
        userId: String,
        blockedUserId: String,
        blockedName: String
    ): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val cleanUser = userId.trim().removePrefix("@")
        val cleanBlocked = blockedUserId.trim().removePrefix("@")
        if (key.isEmpty() || cleanUser.isBlank() || cleanBlocked.isBlank()) return@withContext false

        val payload = JSONObject().apply {
            put("user_id", cleanUser)
            put("blocked_user_id", cleanBlocked)
            put("blocked_name", blockedName.ifBlank { cleanBlocked })
            put("timestamp_ms", System.currentTimeMillis())
        }.toString()
        val corePayload = JSONObject().apply {
            put("user_id", cleanUser)
            put("blocked_user_id", cleanBlocked)
            put("blocked_name", blockedName.ifBlank { cleanBlocked })
        }.toString()

        executePostWithFallback(
            key = key,
            prefer = "resolution=merge-duplicates,return=minimal",
            conflictUrl = "${BackendConfig.SUPABASE_REST_URL}blocks?on_conflict=user_id,blocked_user_id",
            plainUrl = "${BackendConfig.SUPABASE_REST_URL}blocks",
            payloads = listOf(payload, corePayload)
        )
    }

    suspend fun deleteBlock(userId: String, blockedUserId: String): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val cleanUser = userId.trim().removePrefix("@")
        val cleanBlocked = blockedUserId.trim().removePrefix("@")
        if (key.isEmpty() || cleanUser.isBlank() || cleanBlocked.isBlank()) return@withContext false

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}blocks?user_id=ilike.${Uri.encode(cleanUser)}&blocked_user_id=ilike.${Uri.encode(cleanBlocked)}")
            .withSupabaseHeaders(key, "return=minimal")
            .delete()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun fetchBlocksForUser(userId: String): List<BlockedUser> = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val cleanUser = userId.trim().removePrefix("@")
        if (key.isEmpty() || cleanUser.isBlank()) return@withContext emptyList()

        val raw = executeGetWithFallback(
            key,
            "${BackendConfig.SUPABASE_REST_URL}blocks?select=*&user_id=ilike.${Uri.encode(cleanUser)}"
        ) ?: return@withContext emptyList()

        parseSupabaseBlocks(raw)
    }

    // ==================== WebRTC Signaling (public.call_signals) ====================

    suspend fun sendCallSignal(envelope: SignalingEnvelope): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty() || envelope.signalId.isBlank()) return@withContext false

        val signalStatus = when (envelope.type.lowercase()) {
            "offer" -> "ringing"
            "call_accepted", "accepted", "answered", "answer" -> "accepted"
            "call_end", "call_reject" -> "ended"
            else -> "active"
        }
        val cleanSender = envelope.sender.trim().removePrefix("@")
        val cleanReceiver = envelope.receiver.trim().removePrefix("@")

        val payloadWithStatus = JSONObject().apply {
            put("signal_id", envelope.signalId)
            put("type", envelope.type)
            put("status", signalStatus)
            put("sender_id", cleanSender)
            envelope.senderName?.let { put("sender_name", it) }
            put("receiver_id", cleanReceiver)
            envelope.sdp?.let { put("sdp", it) }
            put("is_video", envelope.isVideo)
            envelope.candidate?.let { put("candidate", it) }
            envelope.sdpMid?.let { put("sdp_mid", it) }
            put("sdp_m_line_index", envelope.sdpMLineIndex)
            put("timestamp_ms", envelope.timestampMs)
        }.toString()

        val payloadWithoutStatus = JSONObject().apply {
            put("signal_id", envelope.signalId)
            put("type", envelope.type)
            put("sender_id", cleanSender)
            envelope.senderName?.let { put("sender_name", it) }
            put("receiver_id", cleanReceiver)
            envelope.sdp?.let { put("sdp", it) }
            put("is_video", envelope.isVideo)
            envelope.candidate?.let { put("candidate", it) }
            envelope.sdpMid?.let { put("sdp_mid", it) }
            put("sdp_m_line_index", envelope.sdpMLineIndex)
            put("timestamp_ms", envelope.timestampMs)
        }.toString()

        val sent = executePostWithFallback(
            key = key,
            prefer = "resolution=merge-duplicates,return=minimal",
            conflictUrl = "${BackendConfig.SUPABASE_REST_URL}call_signals?on_conflict=signal_id",
            plainUrl = "${BackendConfig.SUPABASE_REST_URL}call_signals",
            payloads = listOf(payloadWithStatus, payloadWithoutStatus)
        )

        // When callee accepts or ends a call, also update the corresponding offer status in call_signals
        if (envelope.type in setOf("call_accepted", "answer", "call_end", "call_reject") &&
            cleanSender.isNotBlank() && cleanReceiver.isNotBlank()
        ) {
            val offerStatus = if (envelope.type == "call_end" || envelope.type == "call_reject") "ended" else "accepted"
            val patchJson = JSONObject().apply { put("status", offerStatus) }.toString()
            val patchReq = Request.Builder()
                .url("${BackendConfig.SUPABASE_REST_URL}call_signals?type=eq.offer&sender_id=ilike.${Uri.encode(cleanReceiver)}&receiver_id=ilike.${Uri.encode(cleanSender)}")
                .withSupabaseHeaders(key, "return=minimal")
                .patch(patchJson.toRequestBody(jsonMediaType))
                .build()
            runCatching { httpClient.newCall(patchReq).execute().close() }
        }

        sent
    }

    suspend fun pollCallSignals(receiverId: String, sinceMs: Long = 0L): List<SignalingEnvelope> = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val cleanId = receiverId.trim().removePrefix("@")
        if (key.isEmpty() || cleanId.isEmpty()) return@withContext emptyList()

        val encoded = Uri.encode(cleanId)
        val raw = executeGetWithFallback(
            key,
            "${BackendConfig.SUPABASE_REST_URL}call_signals?select=*&receiver_id=ilike.$encoded&order=timestamp_ms.desc&limit=60",
            "${BackendConfig.SUPABASE_REST_URL}call_signals?select=*&receiver_id=ilike.$encoded&order=created_at.desc&limit=60",
            "${BackendConfig.SUPABASE_REST_URL}call_signals?select=*&receiver_id=ilike.$encoded&limit=60"
        ) ?: return@withContext emptyList()

        BackendJsonParser.parseCallSignals(raw).sortedBy { it.timestampMs }
    }

    companion object {
        fun parseSupabaseUsers(raw: String): List<ChatUser> {
            if (raw.isBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                val out = mutableListOf<ChatUser>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val uid = obj.optString("user_id").ifBlank { obj.optString("id") }.trim().removePrefix("@")
                    if (uid.isBlank()) continue
                    val name = obj.optString("name").ifBlank { obj.optString("username") }.ifBlank { uid }.trim()
                    val lastSeen = BackendJsonParser.parseAnyTimestamp(obj.opt("last_seen") ?: 0L)
                    val avatar = obj.optString("avatar_url", "").takeIf { it.isNotBlank() && !it.equals("null", true) }
                        ?.let { BackendConfig.resolveUploadUrl(it) }
                    val explicitOnline = when {
                        obj.has("online") && !obj.isNull("online") -> obj.optBoolean("online")
                        else -> null
                    }
                    val statusText = obj.optString("status", "").takeIf { it.isNotBlank() && !it.equals("null", true) }
                    out.add(
                        ChatUser(
                            userId = uid,
                            name = name,
                            lastSeenEpochMs = lastSeen,
                            explicitOnline = explicitOnline,
                            statusText = statusText,
                            avatarUrl = avatar,
                            bio = obj.optString("bio", "").takeIf { it.isNotBlank() && !it.equals("null", true) },
                            phone = obj.optString("phone", "").takeIf { it.isNotBlank() && !it.equals("null", true) }
                        )
                    )
                }
                out
            }.getOrDefault(emptyList())
        }

        fun parseSupabaseUserFollowCounts(raw: String): Map<String, Pair<Int, Int>> {
            if (raw.isBlank()) return emptyMap()
            return runCatching {
                val arr = JSONArray(raw)
                val map = mutableMapOf<String, Pair<Int, Int>>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val uid = obj.optString("user_id").ifBlank { obj.optString("id") }.trim().removePrefix("@")
                    if (uid.isBlank()) continue
                    val followers = obj.optInt("followers_count", 0).coerceAtLeast(0)
                    val following = obj.optInt("following_count", 0).coerceAtLeast(0)
                    map[uid] = followers to following
                }
                map
            }.getOrDefault(emptyMap())
        }

        fun parseSupabaseFollows(raw: String): List<SocialRelation> {
            if (raw.isBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                val out = mutableListOf<SocialRelation>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val follower = obj.optString("follower_id", "").trim().removePrefix("@")
                    val following = obj.optString("following_id", "").trim().removePrefix("@")
                    if (follower.isBlank() || following.isBlank() || follower.equals(following, true)) continue
                    val ts = BackendJsonParser.parseAnyTimestamp(obj.opt("timestamp_ms") ?: obj.opt("created_at") ?: 0L)
                        ?: System.currentTimeMillis()
                    out.add(SocialRelation(followerId = follower, followingId = following, timestampMs = ts))
                }
                out
            }.getOrDefault(emptyList())
        }

        fun parseSupabasePostLikes(raw: String): List<SupabasePostLike> {
            if (raw.isBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                val out = mutableListOf<SupabasePostLike>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val postId = obj.optString("post_id", "").trim()
                    val userId = obj.optString("user_id", "").trim().removePrefix("@")
                    if (postId.isBlank() || userId.isBlank()) continue
                    val ts = BackendJsonParser.parseAnyTimestamp(obj.opt("created_at") ?: 0L)
                        ?: System.currentTimeMillis()
                    out.add(SupabasePostLike(postId = postId, userId = userId, timestampMs = ts))
                }
                out
            }.getOrDefault(emptyList())
        }

        fun parseSupabasePostComments(raw: String): List<SocialComment> {
            if (raw.isBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                val out = mutableListOf<SocialComment>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim()
                    val postId = obj.optString("post_id", "").trim()
                    val authorId = obj.optString("author_id", "").trim().removePrefix("@")
                    val authorName = obj.optString("author_name", authorId).trim().ifBlank { authorId }
                    val text = obj.optString("text", "").trim()
                    if (id.isBlank() || postId.isBlank() || authorId.isBlank() || text.isBlank()) continue
                    val ts = BackendJsonParser.parseAnyTimestamp(obj.opt("timestamp_ms") ?: obj.opt("created_at") ?: 0L)
                        ?: System.currentTimeMillis()
                    out.add(
                        SocialComment(
                            id = id,
                            postId = postId,
                            authorId = authorId,
                            authorName = authorName,
                            text = text,
                            timestampMs = ts
                        )
                    )
                }
                out
            }.getOrDefault(emptyList())
        }

        fun parseSupabaseBlocks(raw: String): List<BlockedUser> {
            if (raw.isBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                val out = mutableListOf<BlockedUser>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val uid = obj.optString("blocked_user_id", "").trim().removePrefix("@")
                    if (uid.isBlank()) continue
                    val name = obj.optString("blocked_name", uid).trim().ifBlank { uid }
                    val ts = BackendJsonParser.parseAnyTimestamp(obj.opt("timestamp_ms") ?: obj.opt("created_at") ?: 0L)
                        ?: System.currentTimeMillis()
                    out.add(BlockedUser(userId = uid, name = name, timestampMs = ts))
                }
                out
            }.getOrDefault(emptyList())
        }
    }
}
