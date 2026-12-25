package com.synapse.wa.core.security

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File

/**
 * Verifies all Room DAO files use parameterized queries with zero `@RawQuery`
 * and zero Kotlin string interpolation (`$...`) inside `@Query` annotations.
 */
class DaoSqlParameterizationTest {
    @Test
    fun `all Room DAOs use parameterized queries without RawQuery or string interpolation`() {
        val appRoot = resolveAppRoot()
        val srcDir = File(appRoot, "src/main/java")
        assertThat(srcDir.exists()).isTrue()

        val daoFiles =
            srcDir.walkTopDown()
                .filter { it.isFile && it.extension == "kt" && it.readText().contains("@Dao") }
                .toList()
        assertThat(daoFiles).isNotEmpty()

        val violations = mutableListOf<String>()
        val queryBlockRegex = Regex("""@Query\s*\(\s*("{3}[\s\S]*?"{3}|"[^"\\]*(?:\\.[^"\\]*)*")\s*\)""")

        for (file in daoFiles) {
            val content = file.readText()
            val relPath = file.relativeTo(appRoot).path
            if (content.contains("@RawQuery")) {
                violations += "$relPath contains forbidden @RawQuery"
            }
            for (match in queryBlockRegex.findAll(content)) {
                val sqlLiteral = match.groupValues[1]
                if (sqlLiteral.contains('$')) {
                    violations += "$relPath contains string interpolation in @Query: $sqlLiteral"
                }
            }
        }

        assertThat(violations).isEmpty()
    }

    private fun resolveAppRoot(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        return if (File(cwd, "src/main").exists()) cwd else File(cwd, "app")
    }
}
