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
        if (key.isEmpty() || userId.isBlank()) return@withContext false

        val now = System.currentTimeMillis()
        val payload = JSONObject().apply {
            put("user_id", userId.trim())
            put("name", name.trim().ifBlank { userId.trim() })
            if (phone.isNotBlank()) put("phone", phone.trim())
            if (deviceId.isNotBlank()) put("device_id", deviceId.trim())
            if (bio.isNotBlank()) put("bio", bio.trim())
            if (avatarUrl.isNotBlank()) put("avatar_url", avatarUrl.trim())
            put("online", online)
            put("status", if (online) "online" else "offline")
            put("last_seen", now)
        }.toString()

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}users?on_conflict=user_id")
            .withSupabaseHeaders(key, "resolution=merge-duplicates,return=minimal")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun updateUserPresence(userId: String, online: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val cleanId = userId.trim()
        if (key.isEmpty() || cleanId.isEmpty()) return@withContext false

        val payload = JSONObject().apply {
            put("online", online)
            put("status", if (online) "online" else "offline")
            put("last_seen", System.currentTimeMillis())
        }.toString()

        val encodedId = Uri.encode(cleanId)
        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}users?user_id=eq.$encodedId")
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
        val cleanId = userId.trim()
        if (key.isEmpty() || cleanId.isEmpty()) return@withContext false

        val payload = JSONObject().apply {
            put("followers_count", followersCount.coerceAtLeast(0))
            put("following_count", followingCount.coerceAtLeast(0))
        }.toString()

        val encodedId = Uri.encode(cleanId)
        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}users?user_id=eq.$encodedId")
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

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}users?select=*&order=last_seen.desc&limit=500")
            .withSupabaseHeaders(key)
            .get()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string().orEmpty()
            }
        }.getOrNull()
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

        val compactB64 = if (post.mediaUri.startsWith("http", ignoreCase = true) && post.inlineImageBase64.length > 16_000) {
            ""
        } else {
            post.inlineImageBase64
        }
        val payload = JSONObject().apply {
            put("id", post.id)
            put("author_id", post.authorId)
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

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}posts?on_conflict=id")
            .withSupabaseHeaders(key, "resolution=merge-duplicates,return=minimal")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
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

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}posts?select=*&order=timestamp_ms.desc&limit=150")
            .withSupabaseHeaders(key)
            .get()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string().orEmpty()
            }
        }.getOrNull()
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
        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}posts?select=*&author_id=ilike.$encoded&order=timestamp_ms.desc&limit=60")
            .withSupabaseHeaders(key)
            .get()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                BackendJsonParser.parseSocialPosts(resp.body?.string().orEmpty())
            }
        }.getOrDefault(emptyList())
    }

    // ==================== Follows (public.follows) ====================

    suspend fun upsertFollow(
        followerId: String,
        followingId: String,
        timestampMs: Long = System.currentTimeMillis()
    ): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty() || followerId.isBlank() || followingId.isBlank()) return@withContext false

        val payload = JSONObject().apply {
            put("follower_id", followerId.trim())
            put("following_id", followingId.trim())
            put("timestamp_ms", timestampMs)
        }.toString()

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}follows?on_conflict=follower_id,following_id")
            .withSupabaseHeaders(key, "resolution=merge-duplicates,return=minimal")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun deleteFollow(followerId: String, followingId: String): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty() || followerId.isBlank() || followingId.isBlank()) return@withContext false

        val f1 = Uri.encode(followerId.trim())
        val f2 = Uri.encode(followingId.trim())
        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}follows?follower_id=eq.$f1&following_id=eq.$f2")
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

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}follows?select=*&order=timestamp_ms.desc&limit=1000")
            .withSupabaseHeaders(key)
            .get()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                parseSupabaseFollows(resp.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    suspend fun fetchFollowsForUser(userId: String): List<SocialRelation> = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val cleanId = userId.trim().removePrefix("@")
        if (key.isEmpty() || cleanId.isEmpty()) return@withContext emptyList()

        val enc = Uri.encode(cleanId)
        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}follows?select=*&or=(follower_id.ilike.$enc,following_id.ilike.$enc)&limit=500")
            .withSupabaseHeaders(key)
            .get()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                parseSupabaseFollows(resp.body?.string().orEmpty())
            }
        }.getOrDefault(emptyList())
    }

    // ==================== Likes & Comments (public.post_likes, public.post_comments) ====================

    suspend fun upsertPostLike(postId: String, userId: String): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty() || postId.isBlank() || userId.isBlank()) return@withContext false

        val payload = JSONObject().apply {
            put("post_id", postId.trim())
            put("user_id", userId.trim())
        }.toString()

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}post_likes?on_conflict=post_id,user_id")
            .withSupabaseHeaders(key, "resolution=merge-duplicates,return=minimal")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun deletePostLike(postId: String, userId: String): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty() || postId.isBlank() || userId.isBlank()) return@withContext false

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}post_likes?post_id=eq.${Uri.encode(postId)}&user_id=eq.${Uri.encode(userId)}")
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

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}post_likes?select=post_id,user_id,created_at&order=created_at.desc&limit=300")
            .withSupabaseHeaders(key)
            .get()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                parseSupabasePostLikes(resp.body?.string().orEmpty())
            }
        }.getOrDefault(emptyList())
    }

    suspend fun upsertPostComment(comment: SocialComment): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty() || comment.postId.isBlank()) return@withContext false

        val payload = JSONObject().apply {
            put("id", comment.id)
            put("post_id", comment.postId)
            put("author_id", comment.authorId)
            put("author_name", comment.authorName)
            put("text", comment.text)
            put("timestamp_ms", comment.timestampMs)
        }.toString()

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}post_comments?on_conflict=id")
            .withSupabaseHeaders(key, "resolution=merge-duplicates,return=minimal")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun fetchRecentPostComments(): List<SocialComment> = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty()) return@withContext emptyList()

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}post_comments?select=*&order=timestamp_ms.desc&limit=300")
            .withSupabaseHeaders(key)
            .get()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                parseSupabasePostComments(resp.body?.string().orEmpty())
            }
        }.getOrDefault(emptyList())
    }

    // ==================== Blocks (public.blocks) ====================

    suspend fun upsertBlock(
        userId: String,
        blockedUserId: String,
        blockedName: String
    ): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty() || userId.isBlank() || blockedUserId.isBlank()) return@withContext false

        val payload = JSONObject().apply {
            put("user_id", userId.trim())
            put("blocked_user_id", blockedUserId.trim())
            put("blocked_name", blockedName.ifBlank { blockedUserId.trim() })
            put("timestamp_ms", System.currentTimeMillis())
        }.toString()

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}blocks?on_conflict=user_id,blocked_user_id")
            .withSupabaseHeaders(key, "resolution=merge-duplicates,return=minimal")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun deleteBlock(userId: String, blockedUserId: String): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty() || userId.isBlank() || blockedUserId.isBlank()) return@withContext false

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}blocks?user_id=eq.${Uri.encode(userId)}&blocked_user_id=eq.${Uri.encode(blockedUserId)}")
            .withSupabaseHeaders(key, "return=minimal")
            .delete()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun fetchBlocksForUser(userId: String): List<BlockedUser> = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty() || userId.isBlank()) return@withContext emptyList()

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}blocks?select=*&user_id=eq.${Uri.encode(userId)}")
            .withSupabaseHeaders(key)
            .get()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                parseSupabaseBlocks(resp.body?.string().orEmpty())
            }
        }.getOrDefault(emptyList())
    }

    // ==================== WebRTC Signaling (public.call_signals) ====================

    suspend fun sendCallSignal(envelope: SignalingEnvelope): Boolean = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        if (key.isEmpty() || envelope.signalId.isBlank()) return@withContext false

        val payload = JSONObject().apply {
            put("signal_id", envelope.signalId)
            put("type", envelope.type)
            put("sender_id", envelope.sender)
            envelope.senderName?.let { put("sender_name", it) }
            put("receiver_id", envelope.receiver)
            envelope.sdp?.let { put("sdp", it) }
            put("is_video", envelope.isVideo)
            envelope.candidate?.let { put("candidate", it) }
            envelope.sdpMid?.let { put("sdp_mid", it) }
            put("sdp_m_line_index", envelope.sdpMLineIndex)
            put("timestamp_ms", envelope.timestampMs)
        }.toString()

        val req = Request.Builder()
            .url("${BackendConfig.SUPABASE_REST_URL}call_signals?on_conflict=signal_id")
            .withSupabaseHeaders(key, "resolution=merge-duplicates,return=minimal")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun pollCallSignals(receiverId: String, sinceMs: Long): List<SignalingEnvelope> = withContext(Dispatchers.IO) {
        val key = BackendConfig.activeSupabaseKey()
        val cleanId = receiverId.trim()
        if (key.isEmpty() || cleanId.isEmpty()) return@withContext emptyList()

        val encoded = Uri.encode(cleanId)
        val url = "${BackendConfig.SUPABASE_REST_URL}call_signals?select=*&receiver_id=eq.$encoded&timestamp_ms=gte.$sinceMs&order=timestamp_ms.asc&limit=60"
        val req = Request.Builder()
            .url(url)
            .withSupabaseHeaders(key)
            .get()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                BackendJsonParser.parseCallSignals(resp.body?.string().orEmpty())
            }
        }.getOrDefault(emptyList())
    }

    companion object {
        fun parseSupabaseUsers(raw: String): List<ChatUser> {
            if (raw.isBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                val out = mutableListOf<ChatUser>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val uid = obj.optString("user_id").ifBlank { obj.optString("id") }.trim()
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
                    val uid = obj.optString("user_id").ifBlank { obj.optString("id") }.trim()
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
                    val follower = obj.optString("follower_id", "").trim()
                    val following = obj.optString("following_id", "").trim()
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
                    val userId = obj.optString("user_id", "").trim()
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
                    val authorId = obj.optString("author_id", "").trim()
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
                    val uid = obj.optString("blocked_user_id", "").trim()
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
