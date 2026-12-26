package com.synapse.wa.ui

import com.google.common.truth.Truth.assertThat
import com.synapse.wa.ui.theme.SynapseColors
import org.junit.Test
import java.io.File

class MonochromeDesignLintTest {
    @Test
    fun `every approved token is registered in the Aurora Glass palette`() {
        assertThat(SynapseColors.ApprovedPalette).containsAtLeast(
            SynapseColors.PitchBlack,
            SynapseColors.CarbonSurface,
            SynapseColors.PureWhite,
            SynapseColors.MintAccent,
            SynapseColors.AuroraIndigo,
        )
    }

    @Test
    fun `ui source files contain no colors outside the approved design token palette`() {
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
                "FF0E1118", "FF151A25", "FF1C2333", "FF2B3448", "FF252E42",
                "FF3E4A63", "FF8A96AE", "FFB5C0D4", "FFA5B4FC", "FFF4F7FB",
                "FF6EE7B7", "FF818CF8", "FFFCA5A5",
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
