package com.example

import com.example.data.local.ActivityNotificationEntity
import com.example.data.model.ActivityNotification
import com.example.data.model.ActivityType
import com.example.data.model.BlockedUser
import com.example.data.model.ChatMessage
import com.example.data.model.ChatUser
import com.example.data.model.DailyShayariProvider
import com.example.data.model.MediaPayload
import com.example.data.model.MessageDeliveryStatus
import com.example.data.model.MessageKind
import com.example.data.model.SocialActionEnvelope
import com.example.data.model.SocialMediaType
import com.example.data.model.SocialPost
import com.example.data.model.SocialRelation
import com.example.data.model.UserSession
import com.example.data.network.BackendConfig
import com.example.data.network.BackendJsonParser
import com.example.data.network.HeaderSanitizer
import com.example.data.network.MediaUploadService
import com.example.data.network.SupabaseRestClient
import com.example.ui.ChatUiState
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HeaderSanitizerAndSocialTest {

    @Test
    fun headerSanitizer_preventsOkHttpExceptionForDevanagariAndNewlines() {
        val rawId = "अविनाश_01 🚀\n"
        val safeValue = HeaderSanitizer.sanitizeHeaderValue(rawId)
        assertTrue(safeValue.all { it.code in 0x20..0x7E || it.code == 0x09 })

        // Verify OkHttp accepts the sanitized header without IllegalArgumentException
        val request = Request.Builder()
            .url("https://rendar2-o9gq.onrender.com/api/users")
            .header("X-User-Id", safeValue)
            .build()
        assertEquals(safeValue, request.header("X-User-Id"))
    }

    @Test
    fun backendConfig_resolvesRelativeUploadPathsAndCloudinaryUrls() {
        assertEquals(
            "https://rendar2-o9gq.onrender.com/uploads/photo.jpg",
            BackendConfig.resolveUploadUrl("photo.jpg")
        )
        assertEquals(
            "https://rendar2-o9gq.onrender.com/uploads/video.mp4",
            BackendConfig.resolveUploadUrl("/uploads/video.mp4")
        )
        assertEquals(
            "https://res.cloudinary.com/dvjhguyzo/image/upload/v1/hello_sir/test.png",
            BackendConfig.resolveUploadUrl("https://res.cloudinary.com/dvjhguyzo/image/upload/v1/hello_sir/test.png")
        )
    }

    @Test
    fun backendConfig_derivesCloudinaryVideoThumbnailUrl() {
        val thumb = BackendConfig.deriveVideoThumbnailUrl(
            "https://res.cloudinary.com/dvjhguyzo/video/upload/v1700000000/hello_sir/reel_01.mp4?foo=1"
        )
        assertEquals(
            "https://res.cloudinary.com/dvjhguyzo/video/upload/so_0,w_480,c_limit/v1700000000/hello_sir/reel_01.jpg",
            thumb
        )
        assertEquals("", BackendConfig.deriveVideoThumbnailUrl("https://rendar2-o9gq.onrender.com/uploads/clip.mp4"))
        assertEquals("", BackendConfig.deriveVideoThumbnailUrl(null))
    }

    @Test
    fun mediaUploadService_computesCloudinarySha1AndParsesRenderUpload() {
        // Known SHA-1 of "folder=hello_sir&timestamp=1700000000mysecret"
        val sig = MediaUploadService.computeCloudinarySignature(
            params = mapOf("timestamp" to "1700000000", "folder" to "hello_sir"),
            apiSecret = "mysecret"
        )
        assertEquals(40, sig.length)
        assertTrue(sig.all { it in '0'..'9' || it in 'a'..'f' })

        val resolved = MediaUploadService.parseRenderUploadResponse(
            """{"ok": true, "url": "/uploads/clip_01.mp4"}"""
        )
        assertEquals("https://rendar2-o9gq.onrender.com/uploads/clip_01.mp4", resolved)
    }

    @Test
    fun backendJsonParser_parsesIceServersCallSignalsUsersAndNativeMessageFields() {
        val iceJson = """
            {
              "iceServers": [
                {"urls": ["stun:stun.l.google.com:19302"]},
                {"urls": "turn:turn.example.com:3478", "username": "u1", "credential": "p1"}
              ]
            }
        """.trimIndent()
        val iceServers = BackendJsonParser.parseIceServers(iceJson)
        assertEquals(2, iceServers.size)

        val signalJson = """
            {
              "signals": [
                {
                  "signal_id": "sig_1",
                  "type": "offer",
                  "sender_id": "rohit",
                  "sender_name": "Rohit",
                  "receiver_id": "priya",
                  "sdp": "v=0...",
                  "is_video": true,
                  "timestamp": 1700000000
                }
              ]
            }
        """.trimIndent()
        val signals = BackendJsonParser.parseCallSignals(signalJson)
        assertEquals(1, signals.size)
        assertEquals("offer", signals.first().type)
        assertEquals("rohit", signals.first().sender)
        assertTrue(signals.first().isVideo)

        val usersJson = """
            {
              "users": [
                {
                  "user_id": "ankit",
                  "name": "Ankit",
                  "avatar_url": "/uploads/ankit.png",
                  "phone": "+919999999999",
                  "online": true
                }
              ]
            }
        """.trimIndent()
        val users = BackendJsonParser.parseUsers(usersJson)
        assertEquals(1, users.size)
        assertEquals("https://rendar2-o9gq.onrender.com/uploads/ankit.png", users.first().avatarUrl)
        assertEquals("+919999999999", users.first().phone)

        val msgJson = """
            {
              "messages": [
                {
                  "id": "m_media",
                  "sender_id": "ankit",
                  "receiver_id": "me",
                  "message": "pic.jpg",
                  "media_url": "/uploads/pic.jpg",
                  "msg_type": "image",
                  "is_read": true,
                  "timestamp": 1700000000
                },
                {
                  "id": "m_loc",
                  "sender_id": "ankit",
                  "receiver_id": "me",
                  "message": "Here",
                  "latitude": 28.6139,
                  "longitude": 77.2090,
                  "location_label": "Live GPS",
                  "is_read": false,
                  "timestamp": 1700000005
                }
              ]
            }
        """.trimIndent()
        val feed = BackendJsonParser.parseFeed(msgJson)
        assertEquals(2, feed.messages.size)
        val imgMsg = feed.messages[0]
        assertEquals(MessageKind.IMAGE, imgMsg.kind)
        assertEquals(MessageDeliveryStatus.READ, imgMsg.deliveryStatus)
        assertEquals("https://rendar2-o9gq.onrender.com/uploads/pic.jpg", imgMsg.media?.localUri)

        val locMsg = feed.messages[1]
        assertEquals(MessageKind.LOCATION, locMsg.kind)
        assertNotNull(locMsg.location)
        assertEquals(28.6139, locMsg.location!!.latitude, 0.0001)
        assertTrue(locMsg.location!!.isLive)
    }

    @Test
    fun backendJsonParser_preservesDistinctIceCandidatesWithSameIdAndTimestamp() {
        val signalJson = """
            {
              "signals": [
                {
                  "signal_id": "call_123",
                  "type": "ice",
                  "sender_id": "rohit",
                  "receiver_id": "priya",
                  "candidate": "candidate:1 1 UDP 2122260223 192.168.1.5 51000 typ host",
                  "sdp_mid": "0",
                  "sdp_m_line_index": 0,
                  "timestamp": 1700000000
                },
                {
                  "signal_id": "call_123",
                  "type": "ice",
                  "sender_id": "rohit",
                  "receiver_id": "priya",
                  "candidate": {
                    "candidate": "candidate:2 1 UDP 1686052607 203.0.113.10 61000 typ srflx",
                    "sdpMid": "0",
                    "sdpMLineIndex": 0
                  },
                  "timestamp": 1700000000
                }
              ]
            }
        """.trimIndent()
        val parsed = BackendJsonParser.parseCallSignals(signalJson)
        assertEquals(2, parsed.size)
        assertTrue(parsed[0].signalId != parsed[1].signalId)
        assertEquals("candidate:2 1 UDP 1686052607 203.0.113.10 61000 typ srflx", parsed[1].candidate)
    }

    @Test
    fun backendJsonParser_parsesPublicSocialPostsAndSharedReelCards() {
        val supabaseArrayJson = """
            [
              {
                "id": "reel_99",
                "author_id": "rohit",
                "author_name": "Rohit",
                "media_type": "REEL",
                "media_uri": "https://res.cloudinary.com/dvjhguyzo/video/upload/v1/hello_sir/reel_99.mp4",
                "caption": "Morning sunrise reel",
                "timestamp_ms": 1700000001000,
                "likes": 12
              }
            ]
        """.trimIndent()
        val fromArray = BackendJsonParser.parseSocialPosts(supabaseArrayJson)
        assertEquals(1, fromArray.size)
        assertEquals("reel_99", fromArray.first().id)
        assertEquals(SocialMediaType.REEL, fromArray.first().mediaType)
        assertEquals("Morning sunrise reel", fromArray.first().caption)

        val renderItemsJson = """
            {
              "items": [
                {
                  "id": "photo_77",
                  "user_id": "priya",
                  "name": "Priya",
                  "media_type": "PHOTO",
                  "media_url": "/uploads/photo_77.jpg",
                  "caption": "Hello friends",
                  "timestamp": 1700000002
                }
              ]
            }
        """.trimIndent()
        val fromItems = BackendJsonParser.parseSocialPosts(renderItemsJson)
        assertEquals(1, fromItems.size)
        assertEquals("https://rendar2-o9gq.onrender.com/uploads/photo_77.jpg", fromItems.first().mediaUri)

        // Round-trip shared Reel media payload in chat
        val sharedReelMedia = MediaPayload(
            kind = MessageKind.VIDEO,
            displayName = "Morning sunrise reel",
            mimeType = "video/mp4",
            sizeBytes = 0L,
            localUri = "https://res.cloudinary.com/dvjhguyzo/video/upload/v1/hello_sir/reel_99.mp4"
        )
        val encoded = BackendJsonParser.encodeMedia(sharedReelMedia).replace("\"", "\\\"")
        val nowSec = System.currentTimeMillis() / 1000L
        val chatJson = """
            {
              "users": [],
              "messages": [
                {"id": "msg_reel_1", "sender": "rohit", "receiver": "priya", "text": "$encoded", "timestamp": $nowSec}
              ]
            }
        """.trimIndent()
        val feed = BackendJsonParser.parseFeed(chatJson)
        assertEquals(1, feed.messages.size)
        val chatReel = feed.messages.first()
        assertEquals(MessageKind.VIDEO, chatReel.kind)
        assertEquals("Morning sunrise reel", chatReel.media?.displayName)
        assertEquals(
            "https://res.cloudinary.com/dvjhguyzo/video/upload/v1/hello_sir/reel_99.mp4",
            chatReel.media?.localUri
        )
    }

    @Test
    fun supabaseRestClient_parsesUsersFollowsLikesCommentsAndBlocks() {
        val rawUsers = """
            [
              {
                "user_id": "priya_99",
                "name": "Priya",
                "avatar_url": "priya.jpg",
                "bio": "Hello Sir creator",
                "phone": "9876543210",
                "online": true,
                "status": "online",
                "followers_count": 42,
                "following_count": 15,
                "last_seen": 1700000000000
              }
            ]
        """.trimIndent()
        val parsed = SupabaseRestClient.parseSupabaseUsers(rawUsers)
        assertEquals(1, parsed.size)
        assertEquals("priya_99", parsed.first().userId)
        assertEquals("https://rendar2-o9gq.onrender.com/uploads/priya.jpg", parsed.first().avatarUrl)
        assertEquals("Hello Sir creator", parsed.first().bio)
        assertEquals(true, parsed.first().explicitOnline)
        assertEquals("online", parsed.first().statusText)

        val followCounts = SupabaseRestClient.parseSupabaseUserFollowCounts(rawUsers)
        assertEquals(42 to 15, followCounts["priya_99"])

        val follows = SupabaseRestClient.parseSupabaseFollows(
            """[{"follower_id":"rohit","following_id":"priya_99","timestamp_ms":1700000000100}]"""
        )
        assertEquals(1, follows.size)
        assertEquals("rohit", follows.first().followerId)
        assertEquals("priya_99", follows.first().followingId)

        val likes = SupabaseRestClient.parseSupabasePostLikes(
            """[{"post_id":"post_1","user_id":"rohit","created_at":1700000000200}]"""
        )
        assertEquals(1, likes.size)
        assertEquals("post_1", likes.first().postId)

        val comments = SupabaseRestClient.parseSupabasePostComments(
            """[{"id":"cmt_1","post_id":"post_1","author_id":"rohit","author_name":"Rohit","text":"Mast post","timestamp_ms":1700000000300}]"""
        )
        assertEquals(1, comments.size)
        assertEquals("Mast post", comments.first().text)

        val blocks = SupabaseRestClient.parseSupabaseBlocks(
            """[{"user_id":"priya_99","blocked_user_id":"spam_1","blocked_name":"Spammer","timestamp_ms":1700000000400}]"""
        )
        assertEquals(1, blocks.size)
        assertEquals("spam_1", blocks.first().userId)

        val callNotif = ActivityNotification(
            id = "call_sig_1",
            type = ActivityType.CALL,
            actorId = "rohit",
            actorName = "Rohit",
            postSnippet = "Incoming video call",
            timestampMs = 1700000000500L
        )
        val roundTripped = ActivityNotificationEntity.fromDomain(callNotif).toDomain()
        assertEquals(ActivityType.CALL, roundTripped.type)
        assertEquals("Incoming video call", roundTripped.postSnippet)
    }

    @Test
    fun parseFeed_decodesSocialPostsAndSocialActions() {
        val post = SocialPost(
            id = "post_1",
            authorId = "rohit",
            authorName = "Rohit Sharma",
            mediaType = SocialMediaType.QUOTE,
            caption = "Hello Sir Social",
            shayariTag = "प्रेरणा",
            timestampMs = 1700000000000L
        )
        val action = SocialActionEnvelope(
            actionId = "act_1",
            actionType = "comment",
            actorId = "priya",
            actorName = "Priya",
            targetUserId = "rohit",
            postId = "post_1",
            payloadText = "Awesome quote!",
            timestampMs = 1700000005000L
        )

        val encodedPost = BackendJsonParser.encodePost(post).replace("\"", "\\\"")
        val encodedAction = BackendJsonParser.encodeSocialAction(action).replace("\"", "\\\"")
        val nowSec = System.currentTimeMillis() / 1000L

        val json = """
            {
              "users": [],
              "messages": [
                {"id": "m10", "sender": "rohit", "receiver": "all", "text": "$encodedPost", "timestamp": $nowSec},
                {"id": "m11", "sender": "priya", "receiver": "all", "text": "$encodedAction", "timestamp": $nowSec}
              ]
            }
        """.trimIndent()

        val feed = BackendJsonParser.parseFeed(json)
        assertTrue(feed.messages.isEmpty())
        assertEquals(1, feed.posts.size)
        assertEquals("post_1", feed.posts.first().id)
        assertEquals(SocialMediaType.QUOTE, feed.posts.first().mediaType)
        assertEquals(1, feed.socialActions.size)
        assertEquals("comment", feed.socialActions.first().actionType)
        assertEquals("Awesome quote!", feed.socialActions.first().payloadText)
    }

    @Test
    fun chatUiState_sortsActiveThreadsToTopAndSearchesWithAtPrefix() {
        val me = UserSession(userId = "me", name = "Me", deviceLockId = "DEV-1", lockedAtMs = 1L)
        val u1 = ChatUser(userId = "ankit_01", name = "Ankit", explicitOnline = true, phone = "9876500001")
        val u2 = ChatUser(userId = "avinash", name = "अविनाश Verma", explicitOnline = false, phone = "9876543210")

        val state = ChatUiState(
            session = me,
            users = listOf(u1, u2),
            messages = listOf(
                ChatMessage(
                    id = "m1",
                    sender = "avinash",
                    receiver = "me",
                    text = "Namaste!",
                    timestampMs = 9999999999999L
                )
            ),
            exploreQuery = "@AVINASH"
        )

        // Most recent message thread ("avinash") bubbles above online "ankit_01"
        assertEquals(listOf("avinash", "ankit_01"), state.sortedChatUsers.map { it.userId })

        // Explore supports @-prefix + case-insensitive lookup
        assertEquals(listOf("avinash"), state.exploredUsers.map { it.userId })

        // Phone lookup works in Explore & Chats
        val phoneState = state.copy(exploreQuery = "543210", searchQuery = "500001")
        assertEquals(listOf("avinash"), phoneState.exploredUsers.map { it.userId })
        assertEquals(listOf("ankit_01"), phoneState.sortedChatUsers.map { it.userId })
    }

    @Test
    fun chatUiState_resolvesFollowersFollowingAndFiltersBlockedUsers() {
        val me = UserSession(userId = "me", name = "Me", deviceLockId = "DEV-1", lockedAtMs = 1L)
        val u1 = ChatUser(userId = "ankit", name = "Ankit", explicitOnline = true)
        val u2 = ChatUser(userId = "priya", name = "Priya", explicitOnline = true)
        val u3 = ChatUser(userId = "spammer", name = "Spammer", explicitOnline = true)

        val state = ChatUiState(
            session = me,
            users = listOf(u1, u2, u3),
            messages = listOf(
                ChatMessage(id = "m1", sender = "spammer", receiver = "me", text = "Hi", timestampMs = 100L),
                ChatMessage(id = "m2", sender = "ankit", receiver = "me", text = "Hello", timestampMs = 200L)
            ),
            socialRelations = listOf(
                SocialRelation(followerId = "ankit", followingId = "me"),
                SocialRelation(followerId = "me", followingId = "priya")
            ),
            blockedUsers = listOf(BlockedUser(userId = "spammer", name = "Spammer"))
        )

        assertTrue(state.isUserBlocked("SPAMMER"))
        assertFalse(state.isUserBlocked("ankit"))
        assertEquals(listOf("ankit"), state.followersOf("me").map { it.userId })
        assertEquals(listOf("priya"), state.followingOf("me").map { it.userId })
        assertEquals(listOf("ankit", "priya"), state.sortedChatUsers.map { it.userId })
        assertEquals(listOf("ankit", "priya"), state.exploredUsers.map { it.userId })
        assertEquals(2, state.onlineCount)
        assertEquals(1, state.totalUnreadMessages)
    }

    @Test
    fun parseFeed_decodesProfileAvatarRepostLikeAndFollowActions() {
        val avatarAction = SocialActionEnvelope(
            actionId = "ava_1",
            actionType = "profile_avatar",
            actorId = "priya",
            actorName = "Priya",
            targetUserId = "priya",
            payloadText = "https://res.cloudinary.com/dvjhguyzo/image/upload/v1/hello_sir/priya.jpg",
            timestampMs = 1700000010000L
        )
        val repostAction = SocialActionEnvelope(
            actionId = "rep_1",
            actionType = "repost",
            actorId = "rohit",
            actorName = "Rohit",
            targetUserId = "priya",
            postId = "post_9",
            payloadText = "Shared reel",
            timestampMs = 1700000011000L
        )
        val likeAction = SocialActionEnvelope(
            actionId = "lik_1",
            actionType = "like",
            actorId = "rohit",
            actorName = "Rohit",
            targetUserId = "priya",
            postId = "post_9",
            timestampMs = 1700000012000L
        )
        val followAction = SocialActionEnvelope(
            actionId = "fol_1",
            actionType = "follow",
            actorId = "rohit",
            actorName = "Rohit",
            targetUserId = "priya",
            timestampMs = 1700000013000L
        )

        val nowSec = System.currentTimeMillis() / 1000L
        fun esc(env: SocialActionEnvelope) = BackendJsonParser.encodeSocialAction(env).replace("\"", "\\\"")

        val json = """
            {
              "users": [],
              "messages": [
                {"id": "a1", "sender": "priya", "receiver": "all", "text": "${esc(avatarAction)}", "timestamp": $nowSec},
                {"id": "a2", "sender": "rohit", "receiver": "all", "text": "${esc(repostAction)}", "timestamp": $nowSec},
                {"id": "a3", "sender": "rohit", "receiver": "all", "text": "${esc(likeAction)}", "timestamp": $nowSec},
                {"id": "a4", "sender": "rohit", "receiver": "all", "text": "${esc(followAction)}", "timestamp": $nowSec}
              ]
            }
        """.trimIndent()

        val feed = BackendJsonParser.parseFeed(json)
        assertTrue(feed.messages.isEmpty())
        assertEquals(4, feed.socialActions.size)
        assertEquals("profile_avatar", feed.socialActions[0].actionType)
        assertEquals("https://res.cloudinary.com/dvjhguyzo/image/upload/v1/hello_sir/priya.jpg", feed.socialActions[0].payloadText)
        assertEquals("repost", feed.socialActions[1].actionType)
        assertEquals("like", feed.socialActions[2].actionType)
        assertEquals("follow", feed.socialActions[3].actionType)
    }

    @Test
    fun dailyShayariProvider_returnsNonBlankShayari() {
        val s0 = DailyShayariProvider.shayariForToday(0)
        val s1 = DailyShayariProvider.shayariForToday(1)
        assertFalse(s0.hindiText.isBlank())
        assertFalse(s1.hindiText.isBlank())
    }

    @Test
    fun backendJsonParser_normalizesReelMediaTypesAndCallAcceptedSignals() {
        val postsJson = """
            [
              {
                "id": "p_vid",
                "author_id": "@Avinash",
                "author_name": "Avinash",
                "media_type": "video",
                "media_uri": "https://res.cloudinary.com/dvjhguyzo/video/upload/v1/hello_sir/clip.mp4",
                "caption": "Video reel"
              },
              {
                "id": "p_camel",
                "authorId": "@rohit",
                "mediaType": "reel",
                "mediaUrl": "https://rendar2-o9gq.onrender.com/uploads/clip2.mov",
                "caption": "CamelCase reel"
              }
            ]
        """.trimIndent()
        val parsedPosts = BackendJsonParser.parseSocialPosts(postsJson)
        assertEquals(2, parsedPosts.size)
        assertEquals("Avinash", parsedPosts[0].authorId)
        assertEquals(SocialMediaType.REEL, parsedPosts[0].mediaType)
        assertEquals("rohit", parsedPosts[1].authorId)
        assertEquals(SocialMediaType.REEL, parsedPosts[1].mediaType)

        val signalsJson = """
            [
              {"signal_id": "s1", "type": "accepted", "sender_id": "@priya", "receiver_id": "rohit", "timestamp_ms": 1700000001000},
              {"signal_id": "s2", "type": "answered", "sender_id": "priya", "receiver_id": "@rohit", "timestamp_ms": 1700000002000},
              {"signal_id": "s3", "type": "offer", "status": "ended", "sender_id": "rohit", "receiver_id": "priya", "sdp": "v=0", "timestamp_ms": 1700000003000},
              {"signal_id": "s4", "type": "offer", "status": "accepted", "answer": "v=0ans", "sender_id": "priya", "receiver_id": "rohit", "timestamp_ms": 1700000004000}
            ]
        """.trimIndent()
        val parsedSignals = BackendJsonParser.parseCallSignals(signalsJson)
        assertEquals(3, parsedSignals.size)
        assertEquals("call_accepted", parsedSignals[0].type)
        assertEquals("priya", parsedSignals[0].sender)
        assertEquals("call_accepted", parsedSignals[1].type)
        assertEquals("rohit", parsedSignals[1].receiver)
        assertEquals("answer", parsedSignals[2].type)
        assertEquals("v=0ans", parsedSignals[2].sdp)
    }

    @Test
    fun chatUiState_resolvesProfileExtraAndRelationsCaseInsensitivelyWithAtPrefix() {
        val me = UserSession(userId = "Me", name = "Me", deviceLockId = "DEV-1", lockedAtMs = 1L)
        val u1 = ChatUser(userId = "Avinash", name = "Avinash", explicitOnline = true)
        val state = ChatUiState(
            session = me,
            users = listOf(u1),
            profileExtras = mapOf(
                "Avinash" to com.example.data.model.UserProfileExtras(
                    userId = "Avinash",
                    bio = "Creator",
                    followersCount = 3,
                    followingCount = 1,
                    isFollowedByMe = true
                )
            ),
            socialRelations = listOf(
                SocialRelation(followerId = "@me", followingId = "@avinash", timestampMs = 100L),
                SocialRelation(followerId = "AVINASH", followingId = "Me", timestampMs = 200L)
            )
        )

        assertTrue(state.profileExtraFor("avinash")?.isFollowedByMe == true)
        assertTrue(state.profileExtraFor("@AVINASH")?.isFollowedByMe == true)
        assertEquals(listOf("Avinash"), state.followingOf("ME").map { it.userId })
        assertEquals(listOf("Avinash"), state.followersOf("@me").map { it.userId })
    }
}
