package com.example

import com.example.engine.repair.AutoRepairCoordinator
import com.example.engine.repair.GeminiRepairClient
import com.example.engine.repair.RuleBasedCodeRepairer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AutoRepairAndRealErrorsUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun caseA_welcomeViewCharacterShadowing_qualifiesJavaLangCharacterWithoutDeletingClass() {
        val projectCopy = tempFolder.newFolder("sigmex_copy")
        val welcomeFile = File(projectCopy, "app/src/main/java/com/sigmex/game/WelcomeView.kt").apply {
            parentFile?.mkdirs()
            writeText(
                """
                package com.sigmex.game

                class Character(val name: String)

                fun sanitize(ch: Char): Boolean {
                    val t = Character.getType(ch)
                    if (t == Character.SURROGATE.toInt() || t == Character.CONTROL.toInt()) return false
                    if (t == Character.FORMAT.toInt() || t == Character.OTHER_SYMBOL.toInt()) return false
                    if (t == Character.PRIVATE_USE.toInt() || t == Character.UNASSIGNED.toInt()) return false
                    return Character.isLetterOrDigit(ch)
                }
                """.trimIndent()
            )
        }
        val errorLog = """
            ${welcomeFile.absolutePath}:6:23: error: Unresolved reference: getType
            ${welcomeFile.absolutePath}:7:24: error: Unresolved reference: SURROGATE
            ${welcomeFile.absolutePath}:7:58: error: Unresolved reference: CONTROL
            ${welcomeFile.absolutePath}:8:24: error: Unresolved reference: FORMAT
            ${welcomeFile.absolutePath}:8:55: error: Unresolved reference: OTHER_SYMBOL
            ${welcomeFile.absolutePath}:9:24: error: Unresolved reference: PRIVATE_USE
            ${welcomeFile.absolutePath}:9:58: error: Unresolved reference: UNASSIGNED
            ${welcomeFile.absolutePath}:10:22: error: Unresolved reference: isLetterOrDigit
        """.trimIndent()

        val result = RuleBasedCodeRepairer().applySafeRepairs(projectCopy, errorLog)
        assertTrue(result.appliedAnyFix)
        val updated = welcomeFile.readText()
        assertTrue("Project Character class must stay intact!", updated.contains("class Character(val name: String)"))
        assertTrue(updated.contains("java.lang.Character.getType(ch)"))
        assertTrue(updated.contains("java.lang.Character.SURROGATE"))
        assertTrue(updated.contains("java.lang.Character.CONTROL"))
        assertTrue(updated.contains("java.lang.Character.FORMAT"))
        assertTrue(updated.contains("java.lang.Character.OTHER_SYMBOL"))
        assertTrue(updated.contains("java.lang.Character.PRIVATE_USE"))
        assertTrue(updated.contains("java.lang.Character.UNASSIGNED"))
        assertTrue(updated.contains("java.lang.Character.isLetterOrDigit(ch)"))
        assertTrue(result.edits.first().unifiedDiff.contains("+    val t = java.lang.Character.getType(ch)"))
    }

    @Test
    fun caseB_menuViewUnresolvedWing_reportsDiagnosticWithoutDeletingCode() {
        val projectCopy = tempFolder.newFolder("hunter_copy")
        val menuFile = File(projectCopy, "app/src/main/java/com/mrindiahacker/huntersigmex/MenuView.kt").apply {
            parentFile?.mkdirs()
            writeText(
                """
                package com.mrindiahacker.huntersigmex
                class MenuView {
                    fun draw() {
                        wing.render()
                        wing.update()
                    }
                }
                """.trimIndent()
            )
        }
        val helperFile = File(projectCopy, "app/src/main/java/com/mrindiahacker/huntersigmex/WingOverlay.kt").apply {
            parentFile?.mkdirs()
            writeText("package com.mrindiahacker.huntersigmex\nobject wingOverlay")
        }
        val originalMenu = menuFile.readText()
        val errorLog = """
            ${menuFile.absolutePath}:4:9: error: Unresolved reference: wing
            ${menuFile.absolutePath}:5:9: error: Unresolved reference: wing
        """.trimIndent()

        val result = RuleBasedCodeRepairer().applySafeRepairs(projectCopy, errorLog)
        assertFalse("Rule-based repair must NOT fake/delete unknown symbol 'wing'", result.appliedAnyFix)
        assertEquals("Original MenuView.kt must remain untouched", originalMenu, menuFile.readText())
        assertTrue(result.diagnostics.any { it.symbol == "wing" })
        val wingDiag = result.diagnostics.first { it.symbol == "wing" }
        assertTrue(wingDiag.candidateMatches.any { it.contains("wingOverlay") })
        assertTrue(helperFile.exists())
    }

    @Test
    fun caseC_quickCalcDisplayVsViewClash_renamesSafelyAndKeepsResourceId() {
        val projectCopy = tempFolder.newFolder("quickcalc_copy")
        val mainActivity = File(projectCopy, "app/src/main/java/com/demo/quickcalc/MainActivity.kt").apply {
            parentFile?.mkdirs()
            writeText(
                """
                package com.demo.quickcalc
                import android.app.Activity
                import android.view.View
                import android.widget.TextView

                class MainActivity : Activity() {
                    private lateinit var display: TextView
                    fun setup() {
                        display = findViewById(R.id.display)
                        attach(display)
                    }
                    fun attach(v: View) {}
                }
                """.trimIndent()
            )
        }
        val errorLog = "${mainActivity.absolutePath}:10:16: error: Type mismatch: inferred type is Display! but View! was expected\n" +
            "${mainActivity.absolutePath}:10:16: error: actual type is Display!, but View! was expected"

        val result = RuleBasedCodeRepairer().applySafeRepairs(projectCopy, errorLog)
        assertTrue("Expected Display vs View clash rule to fire", result.appliedAnyFix)
        val updated = mainActivity.readText()
        assertTrue(updated.contains("private lateinit var displayView: TextView"))
        assertTrue(updated.contains("displayView = findViewById(R.id.display)"))
        assertTrue(updated.contains("attach(displayView)"))
        assertTrue("R.id.display must NOT be altered", updated.contains("R.id.display"))
    }

    @Test
    fun autoRepairCoordinator_stopsImmediatelyWhenSameErrorRepeats_andExportsFixedZip() {
        val projectCopy = tempFolder.newFolder("loop_copy")
        val file = File(projectCopy, "app/src/main/java/com/sigmex/game/WelcomeView.kt").apply {
            parentFile?.mkdirs()
            writeText(
                """
                package com.sigmex.game
                class Character
                fun check(c: Char) = Character.isLetterOrDigit(c)
                """.trimIndent()
            )
        }
        val fixedZip = File(tempFolder.root, "fixed_out.zip")
        var rebuildCalls = 0
        val session = AutoRepairCoordinator().runRepairLoop(
            projectCopyDir = projectCopy,
            initialErrorLog = "${file.absolutePath}:3:22: error: Unresolved reference: isLetterOrDigit",
            fixedZipOutput = fixedZip,
            allowGeminiApi = false,
            geminiApiKey = null,
            rebuildOnCopy = {
                rebuildCalls++
                // Return exact same error to trigger repeated-error stop.
                AutoRepairCoordinator.RebuildOutcome(
                    succeeded = false,
                    errorLog = "${file.absolutePath}:3:22: error: Unresolved reference: isLetterOrDigit"
                )
            }
        )
        assertFalse(session.succeeded)
        assertEquals(1, rebuildCalls)
        assertTrue(session.stopReason.contains("same build error repeated"))
        assertTrue(session.combinedDiff.contains("java.lang.Character.isLetterOrDigit"))
        assertTrue("Fixed ZIP should be exported when diffs exist", fixedZip.isFile && fixedZip.length() > 0L)
    }

    @Test
    fun geminiRepairClient_rejectsPathTraversalDeletesAndFunctionRemoval() {
        val projectCopy = tempFolder.newFolder("guard_copy")
        val target = File(projectCopy, "app/src/main/java/com/demo/App.kt").apply {
            parentFile?.mkdirs()
            writeText(
                """
                package com.demo
                class App {
                    fun alpha() { println("a") }
                    fun beta() { println("b") }
                    fun gamma() { println("c") }
                }
                """.trimIndent()
            )
        }
        val proposal = GeminiRepairClient.RepairProposal(
            summary = "test guards",
            edits = listOf(
                GeminiRepairClient.ProposedEdit("../evil.kt", "class Evil"),
                GeminiRepairClient.ProposedEdit("app/src/main/java/com/demo/App.kt", ""),
                GeminiRepairClient.ProposedEdit(
                    "app/src/main/java/com/demo/App.kt",
                    "package com.demo\nclass App { fun alpha() { println(\"a\") } }"
                )
            )
        )
        val validation = GeminiRepairClient().validateProposal(projectCopy, proposal)
        assertTrue("All unsafe/destructive edits must be rejected", validation.accepted.isEmpty())
        assertEquals(3, validation.rejectedReasons.size)
        assertTrue(target.readText().contains("fun beta()"))
    }
}
