package com.synapse.wa.ui

import com.google.common.truth.Truth.assertThat
import com.synapse.wa.ui.theme.SynapseColors
import org.junit.Test
import java.io.File

class MonochromeDesignLintTest {
    @Test
    fun `every approved token has zero hue saturation (R == G == B)`() {
        assertThat(SynapseColors.ApprovedPalette).containsAtLeast(
            SynapseColors.PitchBlack,
            SynapseColors.CarbonSurface,
            SynapseColors.PureWhite,
        )
        for (color in SynapseColors.ApprovedPalette) {
            assertThat(color.red).isEqualTo(color.green)
            assertThat(color.green).isEqualTo(color.blue)
        }
    }

    @Test
    fun `ui source files contain no colors outside the monochrome token palette`() {
        val uiRoots =
            listOf(
                locateUiDir("app/src/main/java/com/synapse/wa/ui", "src/main/java/com/synapse/wa/ui"),
                locateUiDir(
                    "app/src/main/java/com/synapse/wa/styletwin/ui",
                    "src/main/java/com/synapse/wa/styletwin/ui",
                ),
                locateUiDir(
                    "app/src/main/java/com/synapse/wa/crypto/ui",
                    "src/main/java/com/synapse/wa/crypto/ui",
                ),
            )

        val hexColorRegex = Regex("""Color\(0x([0-9A-Fa-f]{8})\)""")
        val namedHueColors =
            listOf(
                "Color.Red",
                "Color.Green",
                "Color.Blue",
                "Color.Yellow",
                "Color.Cyan",
                "Color.Magenta",
            )
        val approvedHexes =
            setOf(
                "FF000000", "FF0D0D0D", "FF1A1A1A", "FF262626", "FF333333",
                "FF525252", "FF737373", "FFA3A3A3", "FFD4D4D4", "FFFFFFFF",
            )

        val violations = uiRoots.flatMap { scanUiRoot(it, hexColorRegex, namedHueColors, approvedHexes) }
        assertThat(violations).isEmpty()
    }

    private fun scanUiRoot(
        uiRoot: File,
        hexColorRegex: Regex,
        namedHueColors: List<String>,
        approvedHexes: Set<String>,
    ): List<String> =
        uiRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file -> scanUiFile(file, hexColorRegex, namedHueColors, approvedHexes) }
            .toList()

    private fun scanUiFile(
        file: File,
        hexColorRegex: Regex,
        namedHueColors: List<String>,
        approvedHexes: Set<String>,
    ): List<String> {
        val content = file.readText()
        val hexViolations =
            hexColorRegex.findAll(content)
                .map { it.groupValues[1].uppercase() }
                .filter { it !in approvedHexes }
                .map { hex -> "${file.name}: off-palette hex Color(0x$hex)" }
        val hueViolations =
            namedHueColors
                .filter { content.contains(it) }
                .map { bad -> "${file.name}: forbidden hue $bad" }
        return (hexViolations + hueViolations).toList()
    }

    private fun locateUiDir(
        rootRel: String,
        moduleRel: String,
    ): File = listOf(File(rootRel), File(moduleRel)).first { it.exists() }
}
