package nl.bartvandermeeren.dudan

import nl.bartvandermeeren.dudan.ui.extras.SkillEntry
import nl.bartvandermeeren.dudan.ui.extras.skillEntries
import org.junit.Assert.assertEquals
import org.junit.Test

class SkillFolderTest {
    @Test fun nestedFilesAreReachableWithoutMixingSiblingDirectories() {
        val paths = listOf("scripts/tools/check.py", "scripts/test.py", "scripts/tools/new file.sh",
            "scripts-old/test.py", "notes.md", "notes.md", "SKILL.md")
        assertEquals(listOf(SkillEntry("SKILL.md", false), SkillEntry("scripts", true),
            SkillEntry("scripts-old", true), SkillEntry("notes.md", false)), skillEntries(paths, ""))
        assertEquals(listOf(SkillEntry("scripts/tools", true), SkillEntry("scripts/test.py", false)),
            skillEntries(paths, "scripts"))
        assertEquals(listOf(SkillEntry("scripts/tools/check.py", false), SkillEntry("scripts/tools/new file.sh", false)),
            skillEntries(paths, "scripts/tools"))
    }

    @Test fun malformedPathsDoNotCreateFolders() {
        val paths = listOf("", "../secret", "/root", "dir/../x", "dir/./x", "dir//x", "dir\\x")
        assertEquals(listOf(SkillEntry("SKILL.md", false)), skillEntries(paths, ""))
    }
}
