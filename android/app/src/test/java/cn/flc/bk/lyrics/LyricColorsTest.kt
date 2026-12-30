package cn.flc.bk.lyrics

import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import cn.flc.bk.AppearanceChoice
import cn.flc.bk.contrast
import cn.flc.bk.decodeAppearance
import cn.flc.bk.exportTheme
import cn.flc.bk.mixRgb
import cn.flc.bk.palette
import cn.flc.bk.parseTheme
import cn.flc.bk.playerColorFields
import cn.flc.bk.player.BackdropContrast
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LyricColorsTest {
    private fun theme(tokens: String, base: String = "dark") = """{
        "format":"betterkugou-theme","schemaVersion":1,"version":"1.0.0",
        "id":"test-lyrics","name":"色样","base":"$base","tokens":{$tokens}
    }"""

    @Test fun desktopColorsRemainSeparateFromPrimaryAndPersistOnlyAsNormalizedValues() {
        val preview = parseTheme(theme("""
            "--color-primary":"#73bcff", "--lyric-accent":"#ffce56",
            "--lyric-pending":"rgb(198,230,255)", "--lyric-line":"rgba(245,233,255,.82)",
            "--lyric-translation":"#8fc9", "--lyric-overlay":"PRIVATE_MARK",
            "--spacing-xs":"9px","--spacing-sm":"14px","--spacing-md":"20px",
            "--transition-base":"540ms ease-in-out"
        """))
        assertEquals(9, preview.mapped)
        assertEquals(1, preview.ignored)
        val colors = preview.palette
        assertEquals(0x73bcff, colors.colors["primary"])
        assertEquals(0xffffce56.toInt(), colors.lyrics["accent"])
        assertEquals(0xd1f5e9ff.toInt(), colors.lyrics["line"])
        assertEquals(0x9988ffcc.toInt(), colors.lyrics["translation"])
        val exported = exportTheme(colors)
        val tokens = JSONObject(exported).getJSONObject("tokens")
        assertEquals("#ffce56", tokens.getString("--lyric-accent"))
        assertEquals("#c6e6ff", tokens.getString("--lyric-pending"))
        assertEquals("#f5e9ffd1", tokens.getString("--lyric-line"))
        assertEquals("#88ffcc99", tokens.getString("--lyric-translation"))
        assertFalse(exported.contains("PRIVATE"))
        assertEquals(colors, parseTheme(exported).palette)
        val selected = AppearanceChoice("dark", "imported", colors)
        assertEquals(colors, decodeAppearance(selected.encode()).resolved(false, 0xff0000))
        assertEquals(9.dp, colors.style.space("xs", 7))
        assertEquals(14.dp, colors.style.space("sm", 11))
        assertEquals(20.dp, colors.style.space("md", 12))
        assertEquals(540, colors.style.transitionMs)
    }

    @Test fun aSingleDesktopRoleWorksAndInvalidRolesNeverReachTheExport() {
        val preview = parseTheme(theme("""
            "--lyric-accent":"#aa4499", "--lyric-line":"rgba(256,0,0,0.5)",
            "--lyric-translation":"#f00a00ff00", "--lyric-pending":"rgba(100,2,4,2)",
            "--lyric-text":"url(PRIVATE)", "--lyric-overlay":"#abc"
        """))
        assertEquals(1, preview.mapped)
        assertEquals(5, preview.ignored)
        val exported = exportTheme(preview.palette)
        assertFalse(exported.contains("PRIVATE"))
        assertFalse(exported.contains("--lyric-line"))
        assertEquals(preview.palette, parseTheme(exported).palette)
        for (invalid in listOf("#abcd00ff00", "#1230", "#11223300", "rgba(0,0,0,0)", "var(--color-primary)",
            "rgba(200,200,5,NaN)", "rgba(2,3,4,1.1)", "rgba(2,3,4,-.1)", "url(PRIVATE)")) {
            assertThrows(IllegalArgumentException::class.java) {
                parseTheme(theme(""""--lyric-pending":"$invalid""""))
            }
        }
    }

    @Test fun fullScreenControlsRoundTripWithoutReplacingTheAppOrTheSavedDefault() {
        val preview = parseTheme(theme("""
            "--lyric-background":"#080c1066", "--lyric-text":"#dff",
            "--lyric-text-secondary":"rgb(220,236,249)", "--lyric-text-muted":"rgba(254,245,254,.91)",
            "--lyric-control":"#ccef", "--lyric-track":"rgba(255,255,255,0.2)",
            "--lyric-favorite":"#ff96c1", "--lyric-play-hover":"#e7e9ed",
            "--lyric-overlay":"url(PRIVATE)", "--lyric-hover":"var(--color-danger)"
        """))
        val colors = preview.palette
        val app = palette(true)
        assertEquals(app.colors, colors.colors)
        assertEquals(8, preview.mapped)
        assertEquals(2, preview.ignored)
        assertEquals(playerColorFields.keys, colors.lyrics.keys)
        val ink = checkNotNull(colors.controlInk())
        assertEquals(ink.background, colors.lyricInk()?.background)
        assertEquals(ink.background, ink.playIcon)
        assertEquals(ink.title, ink.progress)
        assertEquals(0xffddffff.toInt(), ink.title.toArgb())
        assertEquals(0xffccccee.toInt(), ink.control.toArgb())
        assertEquals(0xffe7e9ed.toInt(), ink.playHover.toArgb())
        assertTrue(ink.themedPlay)
        assertTrue("track" in ink.adjusted)
        val exported = exportTheme(colors)
        val tokens = JSONObject(exported).getJSONObject("tokens")
        assertEquals("#080c1066", tokens.getString("--lyric-background"))
        assertEquals("#fef5fee8", tokens.getString("--lyric-text-muted"))
        assertEquals("#ffffff33", tokens.getString("--lyric-track"))
        assertEquals("#ccccee", tokens.getString("--lyric-control"))
        assertFalse(exported.contains("PRIVATE"))
        assertFalse(exported.contains("--lyric-hover"))
        assertEquals(colors, parseTheme(exported).palette)
        val stored = decodeAppearance(AppearanceChoice().applying(preview).encode())
        assertEquals(ink, stored.resolved(false).controlInk())
        val reset = decodeAppearance(stored.defaults(clearPersonal = false).encode())
        assertNull(reset.resolved(true).controlInk())
        assertEquals(ink, reset.imported?.controlInk())
        assertNull(stored.defaults(clearPersonal = true).imported)
        val sparse = stored.applying(parseTheme(theme(""""--lyric-favorite":"#abc""""))).resolved(true)
        assertEquals(setOf("favorite"), sparse.lyrics.keys)
        assertNull(sparse.lyricInk())
        assertFalse(checkNotNull(sparse.controlInk()).themedPlay)
        assertFalse(exportTheme(sparse).contains("--lyric-track"))
    }

    @Test fun colorOnlyImportsRejectInvisibleOrMalformedRolesAndCorrectAgainstExtremeCovers() {
        for (role in playerColorFields.keys) {
            for (invalid in listOf("#0000", "rgba(0,0,0,0)", "rgba(0,1,300,.8)", "var(--x)", "url(PRIVATE)")) {
                assertThrows(IllegalArgumentException::class.java) {
                    parseTheme(theme(""""--lyric-$role":"$invalid""""))
                }
            }
        }
        for (base in listOf("dark", "light")) {
            for (value in listOf("#ffffffff", "#000000", "#8003", "#abcdef01", "#ff0000")) {
                val colors = parseTheme(theme(playerColorFields.keys.joinToString(",") {
                    """"--lyric-$it":"$value""""
                }, base)).palette
                val ink = checkNotNull(colors.controlInk())
                val guard = colors.playerContrast()
                assertEquals(guard.base, ink.background.toArgb() and 0xffffff)
                assertEquals(ink.title, ink.progress)
                assertTrue(contrast(ink.progress.toArgb(), ink.track.toArgb()) >= 1.35)
                for (button in listOf(ink.progress, ink.playHover)) {
                    assertTrue(contrast(button.toArgb(), ink.playIcon.toArgb()) >= 4.5)
                }
                for (cover in listOf(0, 0xffffff, 0xff0000, 0x00ff00, 0x0000ff)) {
                    val surface = mixRgb(guard.base, cover, guard.maxShare)
                    for (color in listOf(ink.title, ink.secondary, ink.muted, ink.playHover)) {
                        assertEquals(1f, color.alpha, 0f)
                        assertTrue("$base $value $cover $color", contrast(color.toArgb(), surface) >= 4.5)
                    }
                    for (color in listOf(ink.control, ink.track, ink.favorite)) {
                        assertEquals(1f, color.alpha, 0f)
                        assertTrue("$base $value $cover $color", contrast(color.toArgb(), surface) >= 3)
                    }
                }
            }
        }
    }

    @Test fun customInkSurvivesHostileCoverPixelsAndDistinguishesIdenticalRoleColors() {
        for (dark in listOf(true, false)) {
            val base = if (dark) "dark" else "light"
            for (value in listOf("#111111", "#fafafa", "#11223301", "rgba(135,130,122,0.3)")) {
                val source = theme(listOf("accent", "line", "pending", "translation").joinToString(",") {
                    """"--lyric-$it":"$value""""
                }, base)
                val colors = parseTheme(source).palette
                val ink = checkNotNull(colors.lyricInk())
                val guard = BackdropContrast(colors.colors.getValue("background"), dark)
                assertEquals(guard.base, ink.background.toArgb() and 0xffffff)
                assertNotEquals(ink.accent, ink.pending)
                assertNotEquals(ink.accent, ink.line)
                for (cover in listOf(0, 0xffffff, 0xff0000, 0x00ff00, 0x0000ff)) {
                    val background = mixRgb(guard.base, cover, guard.maxShare)
                    for (role in listOf(ink.accent, ink.pending, ink.line, ink.translation)) {
                        assertEquals(1f, role.alpha, 0f)
                        assertTrue("$base $value $cover $role", contrast(role.toArgb(), background) >= 4.5)
                    }
                }
                assertEquals(colors, parseTheme(exportTheme(colors)).palette)
            }
        }
    }

    @Test fun legacyPrimaryMirrorAndBuiltInThemesDoNotEnableNewPlayerEffects() {
        val old = parseTheme(theme(""""--color-primary":"#73bcff","--lyric-accent":"#73bcff"""")).palette
        assertNull(old.lyricInk())
        assertNull(old.controlInk())
        assertNull(decodeAppearance(AppearanceChoice("dark", "imported", old).encode()).imported?.lyricInk())
        for (dark in listOf(true, false)) {
            val original = palette(dark)
            val restored = parseTheme(exportTheme(original)).palette
            assertEquals(original, restored)
            assertNull(restored.lyricInk())
            assertNull(restored.controlInk())
            assertEquals(7.dp, restored.style.space("xs", 7))
            assertNull(restored.style.transitionMs)
        }
    }
}
