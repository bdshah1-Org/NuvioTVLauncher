package com.nuvio.tv.youtube

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nuvio.tv.core.profile.ActiveProfile
import com.nuvio.tv.livetv.record.RecordingResume
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class YouTubeWatchedProgressTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ActiveProfile.id = 1
        context.getSharedPreferences("youtube_progress", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("youtube_progress_p2", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("livetv_recording_resume", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        ActiveProfile.id = 1
    }

    @Test
    fun `cardWatchedPercent takes max of account and local progress`() {
        val videoId = "dQw4w9WgXcQ"
        assertEquals(42, cardWatchedPercent(context, videoId, accountPercent = 42))

        // Local 10% must not shadow higher account 65%
        YouTubeProgress.seed(context, videoId, positionMs = 60_000L, durationMs = 600_000L)
        assertEquals(65, cardWatchedPercent(context, videoId, accountPercent = 65))

        // Higher local 80% wins over lower account 20%
        YouTubeProgress.clearVideo(context, videoId)
        YouTubeProgress.seed(context, videoId, positionMs = 480_000L, durationMs = 600_000L)
        assertEquals(80, cardWatchedPercent(context, videoId, accountPercent = 20))

        // Locally finished counts as 100
        YouTubeProgress.clearVideo(context, videoId)
        YouTubeProgress.seed(context, videoId, positionMs = 590_000L, durationMs = 600_000L)
        assertEquals(100, cardWatchedPercent(context, videoId, accountPercent = 40))
    }

    @Test
    fun `seed updates stale local position with newer account position while preserving local ahead`() {
        val videoId = "abc12345678"
        // Stale 10% local vs 65% account
        YouTubeProgress.seed(context, videoId, positionMs = 60_000L, durationMs = 600_000L)
        assertEquals(60_000L, YouTubeProgress.resumeMs(context, videoId))
        assertEquals(60_000L, YouTubeProgress.resumeMs(context, YouTubeProgress.ID_PREFIX + videoId))

        YouTubeProgress.seed(context, videoId, positionMs = 390_000L, durationMs = 600_000L)
        assertEquals(390_000L, YouTubeProgress.resumeMs(context, videoId))

        // Local ahead (80% local vs 20% account) must be preserved
        YouTubeProgress.seed(context, videoId, positionMs = 480_000L, durationMs = 600_000L)
        YouTubeProgress.seed(context, videoId, positionMs = 120_000L, durationMs = 600_000L)
        assertEquals(480_000L, YouTubeProgress.resumeMs(context, videoId))

        // Invalid bounds are ignored
        YouTubeProgress.seed(context, "ignoredZeroPos", positionMs = 0L, durationMs = 600_000L)
        assertEquals(0L, YouTubeProgress.resumeMs(context, "ignoredZeroPos"))
        YouTubeProgress.seed(context, "ignoredZeroDur", positionMs = 30_000L, durationMs = 0L)
        assertEquals(0L, YouTubeProgress.resumeMs(context, "ignoredZeroDur"))
    }

    @Test
    fun `resumeMs returns zero when local or account is finished`() {
        val videoId = "fin12345678"
        // Stale 10% local, then account reaches >= 95%
        YouTubeProgress.seed(context, videoId, positionMs = 60_000L, durationMs = 600_000L)
        YouTubeProgress.seed(context, videoId, positionMs = 570_000L, durationMs = 600_000L)
        assertEquals(0L, YouTubeProgress.resumeMs(context, videoId))

        // Clearing stale local when account is >= 95% also leaves resume at 0 while card shows finished
        val clearedId = "finClear5678"
        YouTubeProgress.seed(context, clearedId, positionMs = 60_000L, durationMs = 600_000L)
        YouTubeProgress.clearVideo(context, clearedId)
        assertEquals(0L, YouTubeProgress.resumeMs(context, clearedId))
        assertEquals(95, cardWatchedPercent(context, clearedId, accountPercent = 95))
    }

    @Test
    fun `progress and clearVideo are isolated per profile`() {
        val videoId = "prof1234567"
        val otherVideo = "keep1234567"

        ActiveProfile.id = 1
        YouTubeProgress.seed(context, videoId, positionMs = 90_000L, durationMs = 600_000L)
        YouTubeProgress.seed(context, otherVideo, positionMs = 45_000L, durationMs = 600_000L)

        ActiveProfile.id = 2
        assertEquals(0L, YouTubeProgress.resumeMs(context, videoId))
        YouTubeProgress.seed(context, videoId, positionMs = 240_000L, durationMs = 600_000L)
        assertEquals(240_000L, YouTubeProgress.resumeMs(context, videoId))

        // Profile 1 still has its own position
        ActiveProfile.id = 1
        assertEquals(90_000L, YouTubeProgress.resumeMs(context, videoId))

        // Start from beginning clears only the targeted video in the active profile
        YouTubeProgress.clearVideo(context, videoId)
        assertEquals(0L, YouTubeProgress.resumeMs(context, videoId))
        assertNull(YouTubeProgress.localPercentOrNull(context, videoId))
        assertEquals(45_000L, YouTubeProgress.resumeMs(context, otherVideo))

        // Profile 2 is untouched by profile 1 clearVideo
        ActiveProfile.id = 2
        assertEquals(240_000L, YouTubeProgress.resumeMs(context, videoId))

        // removeProfile(2) clears profile 2 only
        YouTubeProgress.removeProfile(context, 2)
        assertEquals(0L, YouTubeProgress.resumeMs(context, videoId))
        ActiveProfile.id = 1
        assertEquals(45_000L, YouTubeProgress.resumeMs(context, otherVideo))
    }

    @Test
    fun `normal recordings continue to use RecordingResume`() {
        val recordingId = "rec:channel-1:20261229"
        RecordingResume.save(context, recordingId, positionMs = 75_000L, durationMs = 3_600_000L)
        assertEquals(75_000L to 3_600_000L, RecordingResume.load(context, recordingId))
    }
}
